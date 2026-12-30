package com.admirror.app;

import android.os.ParcelFileDescriptor;

interface IMirrorUserService {
    void destroy() = 16777114;

    boolean startAudio(
        in ParcelFileDescriptor writeFd,
        int audioMode,
        int formatCode,
        int targetSampleRate,
        int targetChannels,
        int opusBitrateBps
    ) = 1;
    void stopAudio() = 2;

    boolean startVideo(
        in ParcelFileDescriptor writeFd,
        String mimeType,
        int width,
        int height,
        int bitrateBps,
        int fps,
        boolean createNewDisplay,
        int virtualDpi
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

    boolean injectTouch(int action, float normX, float normY) = 14;
    boolean injectScroll(float normX, float normY, float hScroll, float vScroll) = 15;
    boolean injectKey(int keyCode, int metaState) = 16;
    boolean injectText(String text) = 17;

    int getActiveVideoDisplayId() = 18;
    String[] listLaunchableApps() = 19;
    boolean launchAppOnDisplay(String componentName, int displayId) = 20;

    boolean sendGamepadState(
        float lx, float ly,
        float rx, float ry,
        float l2, float r2,
        int buttonsMask,
        int hat
    ) = 21;
    void disconnectGamepad() = 22;
}
