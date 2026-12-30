package com.admirror.app;

import android.os.ParcelFileDescriptor;

interface IMirrorUserService {
    void destroy() = 16777114;

    boolean startAudio(in ParcelFileDescriptor writeFd, int audioMode) = 1;
    void stopAudio() = 2;

    boolean startVideo(
        in ParcelFileDescriptor writeFd,
        String mimeType,
        int width,
        int height,
        int bitrateBps,
        int fps
    ) = 3;
    void stopVideo() = 4;
    void requestKeyFrame() = 5;

    int[] getDisplayInfo() = 6;
    String[] getSupportedVideoCodecs() = 7;

    boolean setDozeWhitelist(String packageName, boolean enabled) = 8;
    boolean isDozeWhitelisted(String packageName) = 9;
    String getLastError() = 10;

    String probeDeviceEnvironment() = 11;
    String getDebugLogs() = 12;
    void clearDebugLogs() = 13;
}
