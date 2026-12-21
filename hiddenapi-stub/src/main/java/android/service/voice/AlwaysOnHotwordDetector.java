package android.service.voice;

/**
 * Compile-only stub of the hidden (@SystemApi) framework class, absent from
 * the public SDK android.jar. Never packaged (compileOnly): at runtime the
 * real framework class from the boot classpath is used. Signatures mirror
 * AOSP AlwaysOnHotwordDetector.Callback / EventPayload.
 */
public abstract class AlwaysOnHotwordDetector {
    public static class EventPayload {
        public EventPayload() {}
    }

    public abstract static class Callback {
        public Callback() {}
        public abstract void onAvailabilityChanged(int status);
        public abstract void onDetected(EventPayload payload);
        public void onError() {}
        public void onRecognitionPaused() {}
        public void onRecognitionResumed() {}
    }

    public boolean startRecognition() { return false; }
    public boolean stopRecognition() { return false; }
    public void destroy() {}
}
