//! Traffic class for CarPlay media sockets.

use std::{io, mem, net::SocketAddr, os::fd::{AsRawFd, RawFd}};
use tokio::net::{TcpStream, UdpSocket};

const MEDIA_DSCP: u8 = 32;
const VOICE_DSCP: u8 = 48;
/// Linux/Android `TCP_NOTSENT_LOWAT` socket option number (`IPPROTO_TCP`).
#[cfg(any(target_os = "linux", target_os = "android"))]
const TCP_NOTSENT_LOWAT_OPT: libc::c_int = 25;
/// 主屏视频 TCP 队列防膨胀参数：限制内核未发数据水位 128KB、发送缓冲上限 512KB。
#[cfg(any(target_os = "linux", target_os = "android"))]
const VIDEO_TCP_NOTSENT_LOWAT_BYTES: libc::c_int = 128 * 1024;
#[cfg(any(target_os = "linux", target_os = "android"))]
const VIDEO_TCP_SNDBUF_BYTES: libc::c_int = 512 * 1024;

fn traffic_class_option(address: SocketAddr) -> (libc::c_int, libc::c_int) {
    if address.ip().to_canonical().is_ipv4() {
        (libc::IPPROTO_IP, libc::IP_TOS)
    } else {
        (libc::IPPROTO_IPV6, libc::IPV6_TCLASS)
    }
}

fn read_traffic_class(fd: RawFd, (level, option): (libc::c_int, libc::c_int)) -> io::Result<libc::c_int> {
    let mut value: libc::c_int = 0;
    let mut length = mem::size_of_val(&value) as libc::socklen_t;
    let status = unsafe {
        libc::getsockopt(fd, level, option, (&mut value as *mut libc::c_int).cast(), &mut length)
    };
    if status == 0 { Ok(value) } else { Err(io::Error::last_os_error()) }
}

pub(crate) fn configure_cs4(socket: &TcpStream) -> io::Result<libc::c_int> {
    configure(socket.as_raw_fd(), traffic_class_option(socket.peer_addr()?), MEDIA_DSCP)
}

/// 标记 RTSP 控制/事件 TCP 为 DSCP CS6（48 → Wi-Fi WMM AC_VO），避免视频流（AC_VI）反向饿死保活心跳与触控/HUD。
pub(crate) fn configure_control_cs6(socket: &TcpStream, role: &str) {
    let prefix = format!("RTSP-QOS: role={role} requested_dscp={VOICE_DSCP}");
    let result = socket.peer_addr().and_then(|peer| {
        configure(socket.as_raw_fd(), traffic_class_option(peer), VOICE_DSCP)
    });
    log_configuration(&prefix, result);
}

/// 为主屏视频 TCP 限制内核未发送数据水位与发送缓冲区上限，避免 2.4GHz 拥塞时产生兆级 Bufferbloat。
#[cfg(any(target_os = "linux", target_os = "android"))]
pub(crate) fn configure_video_low_latency(socket: &TcpStream, stream_id: i64) -> (io::Result<libc::c_int>, io::Result<libc::c_int>) {
    let fd = socket.as_raw_fd();
    let set_and_read = |level: libc::c_int, option: libc::c_int, requested: libc::c_int| -> io::Result<libc::c_int> {
        let status = unsafe {
            libc::setsockopt(fd, level, option, (&requested as *const libc::c_int).cast(),
                mem::size_of_val(&requested) as libc::socklen_t)
        };
        if status != 0 { return Err(io::Error::last_os_error()); }
        read_traffic_class(fd, (level, option))
    };
    let sndbuf = set_and_read(libc::SOL_SOCKET, libc::SO_SNDBUF, VIDEO_TCP_SNDBUF_BYTES);
    let lowat = set_and_read(libc::IPPROTO_TCP, TCP_NOTSENT_LOWAT_OPT, VIDEO_TCP_NOTSENT_LOWAT_BYTES);
    let fmt_opt = |res: &io::Result<libc::c_int>| match res {
        Ok(val) => val.to_string(),
        Err(err) => format!("err({err})"),
    };
    crate::emit_log(&format!(
        "VIDEO-TCP-OPT: streamConnectionID={stream_id} sndbuf_req={} sndbuf_actual={} notsent_lowat_req={} notsent_lowat_actual={}",
        VIDEO_TCP_SNDBUF_BYTES, fmt_opt(&sndbuf), VIDEO_TCP_NOTSENT_LOWAT_BYTES, fmt_opt(&lowat),
    ));
    (sndbuf, lowat)
}

#[cfg(not(any(target_os = "linux", target_os = "android")))]
pub(crate) fn configure_video_low_latency(_socket: &TcpStream, _stream_id: i64) -> (io::Result<libc::c_int>, io::Result<libc::c_int>) {
    (Ok(0), Ok(0))
}

fn configure(fd: RawFd, options: (libc::c_int, libc::c_int), dscp: u8) -> io::Result<libc::c_int> {
    let (level, option) = options;
    let value = (libc::c_int::from(dscp) << 2) | (read_traffic_class(fd, options)? & 0b11);
    let status = unsafe {
        libc::setsockopt(fd, level, option, (&value as *const libc::c_int).cast(),
            mem::size_of_val(&value) as libc::socklen_t)
    };
    if status != 0 { return Err(io::Error::last_os_error()); }
    read_traffic_class(fd, options)
}

fn udp_options(socket: &UdpSocket) -> io::Result<(libc::c_int, libc::c_int)> {
    socket.peer_addr().or_else(|_| socket.local_addr()).map(traffic_class_option)
}

fn configure_udp(socket: &UdpSocket, dscp: u8) -> io::Result<libc::c_int> {
    configure(socket.as_raw_fd(), udp_options(socket)?, dscp)
}

pub(crate) fn configure_audio(socket: &UdpSocket, role: &str, _realtime_voice: bool, rtsp: u64, stream_id: i64) {
    // 统一将所有实时音频 UDP（含媒体 RTP/RTCP、独立导航、通话）标记为 CS6（DSCP=48 / 0xC0），
    // 避免默认 RFC 8325 映射下 EF 落入 AC_VI，同时消除 AudioOut 构造时的二次静默覆盖。
    let dscp = VOICE_DSCP;
    let prefix = format!("AUDIO-QOS: RTSP#{rtsp} streamConnectionID={stream_id} socket={role} requested_dscp={dscp}");
    log_configuration(&prefix, configure_udp(socket, dscp));
}

pub(crate) fn configure_timing(socket: &std::net::UdpSocket, local: SocketAddr, rtsp: u64) {
    let prefix = format!("AUDIO-QOS: RTSP#{rtsp} socket=timing_udp localPort={} requested_dscp={VOICE_DSCP}", local.port());
    log_configuration(&prefix, configure(socket.as_raw_fd(), traffic_class_option(local), VOICE_DSCP));
}

#[cfg(test)]
pub(crate) fn timing_dscp(socket: &std::net::UdpSocket) -> io::Result<libc::c_int> {
    let options = traffic_class_option(socket.local_addr()?);
    read_traffic_class(socket.as_raw_fd(), options).map(|value| value >> 2)
}

fn log_configuration(prefix: &str, result: io::Result<libc::c_int>) {
    match result {
        Ok(actual) => crate::emit_log(&format!("{prefix} readback_dscp={} traffic_class=0x{actual:02x}", actual >> 2)),
        Err(error) => crate::emit_log(&format!("{prefix} error={error}")),
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use tokio::net::{TcpListener, TcpStream};

    fn read_udp_traffic_class(socket: &UdpSocket) -> io::Result<libc::c_int> {
        read_traffic_class(socket.as_raw_fd(), udp_options(socket)?)
    }

    #[tokio::test]
    async fn audio_qos_marks_connected_data_and_unconnected_control_without_touching_other_sockets() {
        use tokio::net::UdpSocket;
        for address in ["127.0.0.1:0", "[::1]:0"] {
            let data = UdpSocket::bind(address).await.unwrap();
            let control = UdpSocket::bind(address).await.unwrap();
            let unrelated = UdpSocket::bind(address).await.unwrap();
            data.connect(unrelated.local_addr().unwrap()).await.unwrap();
            assert_eq!(configure_udp(&data, 32).unwrap() >> 2, 32);
            assert_eq!(configure_udp(&control, 48).unwrap() >> 2, 48);
            assert_eq!(read_udp_traffic_class(&unrelated).unwrap() >> 2, 0);
        }
    }

    #[tokio::test]
    async fn cs4_is_applied_and_read_back_only_on_the_selected_ipv4_and_ipv6_video_socket() {
        for address in ["127.0.0.1:0", "[::1]:0"] {
            let listener = TcpListener::bind(address).await.unwrap();
            let address = listener.local_addr().unwrap();
            let baseline = TcpStream::connect(address).await.unwrap();
            let (_baseline_peer, _) = listener.accept().await.unwrap();
            let video = TcpStream::connect(address).await.unwrap();
            let (_video_peer, _) = listener.accept().await.unwrap();
            let read = |socket: &TcpStream| read_traffic_class(socket.as_raw_fd(), traffic_class_option(address)).unwrap() >> 2;
            assert_eq!(read(&baseline), 0);
            assert_eq!(configure_cs4(&video).unwrap() >> 2, 32);
            assert_eq!(read(&video), 32);
            assert_eq!(read(&baseline), 0);
        }
    }

    #[tokio::test]
    async fn control_cs6_and_video_low_latency_options_apply_cleanly() {
        let listener = TcpListener::bind("127.0.0.1:0").await.unwrap();
        let address = listener.local_addr().unwrap();
        let control = TcpStream::connect(address).await.unwrap();
        let (_peer1, _) = listener.accept().await.unwrap();
        configure_control_cs6(&control, "test_control");
        let dscp = read_traffic_class(control.as_raw_fd(), traffic_class_option(address)).unwrap() >> 2;
        assert_eq!(dscp, VOICE_DSCP as libc::c_int);

        let video = TcpStream::connect(address).await.unwrap();
        let (_peer2, _) = listener.accept().await.unwrap();
        let (sndbuf, lowat) = configure_video_low_latency(&video, 42);
        assert!(sndbuf.unwrap() > 0);
        #[cfg(any(target_os = "linux", target_os = "android"))]
        assert_eq!(lowat.unwrap(), VIDEO_TCP_NOTSENT_LOWAT_BYTES);
    }
}
