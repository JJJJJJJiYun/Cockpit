#!/usr/bin/env bash
# 为个人 Fork 生成正式 Release 签名密钥并导出 GitHub Actions Secrets 清单。
set -euo pipefail
umask 077
set -C

ROOT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
cd "$ROOT_DIR"

KEYSTORE_PATH="${KEYSTORE_PATH:-release.jks}"
KEY_ALIAS="${KEY_ALIAS:-hypercar}"
DNAME="${KEY_DNAME:-CN=HyperCar Fork, OU=Personal, O=HyperCar, L=Local, ST=Local, C=CN}"

for output in "$KEYSTORE_PATH" keystore.properties release/keystore_base64.txt release/HYPERCAR-SECRETS.txt; do
  if [[ -e "$output" || -L "$output" ]]; then
    echo "ERROR: $output 已存在，为避免覆盖签名材料已中止。" >&2
    exit 1
  fi
done
if [[ -L release || ( -e release && ! -d release ) ]]; then
  echo "ERROR: release 必须是本地目录。" >&2
  exit 1
fi

if [[ -z "${KEYTOOL:-}" ]]; then
  if [[ -n "${JAVA_HOME:-}" && -x "$JAVA_HOME/bin/keytool" ]]; then
    KEYTOOL="$JAVA_HOME/bin/keytool"
  elif command -v keytool >/dev/null; then
    KEYTOOL="$(command -v keytool)"
  else
    KEYTOOL="/home/bot/.local/jdk/jdk-17/bin/keytool"
  fi
fi
if ! command -v "$KEYTOOL" >/dev/null; then
  echo "ERROR: 未找到 keytool，请安装 JDK 17 或设置 JAVA_HOME。" >&2
  exit 1
fi

STORE_PASS="${KEYSTORE_PASSWORD:-${KEY_PASSWORD:-$(openssl rand -hex 16 2>/dev/null || python3 -c 'import secrets; print(secrets.token_hex(16))')}}"
if [[ "${KEY_PASSWORD-$STORE_PASS}" != "$STORE_PASS" ]]; then
  echo "ERROR: PKCS12 要求 KEY_PASSWORD 与 KEYSTORE_PASSWORD 相同。" >&2
  exit 1
fi
export STORE_PASS

# Stage the keystore privately. Publish nothing until keytool has read the certificate back.
stage="$(mktemp -d)"
trap 'rm -f -- "$stage/key.p12"; rmdir -- "$stage"' EXIT
"$KEYTOOL" -genkeypair -v -keystore "$stage/key.p12" -storetype PKCS12 \
  -alias "$KEY_ALIAS" -keyalg RSA -keysize 4096 -validity 9125 \
  -storepass:env STORE_PASS -keypass:env STORE_PASS -dname "$DNAME"

CERT_SHA256="$("$KEYTOOL" -J-Duser.language=en -list -v -keystore "$stage/key.p12" \
  -storepass:env STORE_PASS -alias "$KEY_ALIAS" \
  | awk '/SHA256:/ {print $2}' | tr -d ': \r\n' | tr 'A-F' 'a-f')"
if [[ ! "$CERT_SHA256" =~ ^[0-9a-f]{64}$ ]]; then
  echo "ERROR: 无法验证证书 SHA-256 指纹。" >&2
  exit 1
fi

mkdir -p release
chmod 700 release
cat "$stage/key.p12" > "$KEYSTORE_PATH"
cat > keystore.properties <<PROPERTIES
storeFile=$KEYSTORE_PATH
storeType=PKCS12
storePassword=$STORE_PASS
keyAlias=$KEY_ALIAS
keyPassword=$STORE_PASS
PROPERTIES

base64 < "$KEYSTORE_PATH" | tr -d '\r\n' > release/keystore_base64.txt
cat > release/HYPERCAR-SECRETS.txt <<SECRETS
# 将以下 5 项添加到 GitHub 仓库：
# Settings -> Secrets and variables -> Actions -> New repository secret

KEYSTORE_BASE64=<见 release/keystore_base64.txt 全文（单行无换行）>
KEYSTORE_PASSWORD=$STORE_PASS
KEY_ALIAS=$KEY_ALIAS
KEY_PASSWORD=$STORE_PASS
EXPECTED_CERT_SHA256=$CERT_SHA256
SECRETS

echo "已生成 $KEYSTORE_PATH、keystore.properties 和 release/ 下的 Secrets 清单。"
echo "证书 SHA-256: $CERT_SHA256"
echo "请妥善离线备份密钥和 release/HYPERCAR-SECRETS.txt，切勿提交签名材料。"
