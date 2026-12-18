package io.github.cockpit.shizuku;

import android.os.Bundle;
import io.github.cockpit.shizuku.ICockpitRemoteProcess;
import io.github.cockpit.shizuku.ICockpitUserServiceConnection;

interface ICockpitShellService {
    int getVersion();
    int getUid();
    int checkPermission(String permission);
    ICockpitRemoteProcess newProcess(in String[] cmd, in String[] env, String dir);
    boolean checkSelfPermission();
    int addUserService(ICockpitUserServiceConnection conn, in Bundle options);
    int removeUserService(ICockpitUserServiceConnection conn, in Bundle options);
    void attachUserService(IBinder binder, in Bundle options);
    void exit();
}
