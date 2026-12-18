package io.github.cockpit.shizuku;

interface ICockpitUserServiceConnection {
    oneway void connected(IBinder service);
    oneway void died();
}
