package dev.mandel.layer.helm.server;

oneway interface IHelmListener {
    /** The owner opened an app Helm is using; it was moved back to this screen. */
    void onOpenedByOwner(int screen);
    void onPreview(int screen, String availability);
    void onScreenDirty(int screen, String token);
    void onWatchTaken(int screen, String token);
    void onCallState(String callId, String state, String detail);
}
