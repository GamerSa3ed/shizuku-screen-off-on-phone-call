package com.olegsvs.screenoffonphonecall;

interface IScreenOffService {
    void destroy() = 16777114;
    void exit() = 1;
    void turnScreenOff() = 2;
    void turnScreenOn() = 3;
    boolean isScreenOn() = 4;
    String getServiceInfo() = 5;
    /**
     * Active audio playback clients as seen from this process (shell/root uid), one entry per
     * player: "package|playerState|usage". A regular app gets anonymized configurations without
     * the player's package name, this process does not.
     */
    String[] getActivePlaybackClients() = 6;
}
