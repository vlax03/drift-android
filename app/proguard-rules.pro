# Keep Room entities, DAOs, sync workers, transcription workers & sherpa-onnx JNI classes
-keep class com.k2fsa.sherpa.onnx.** { *; }
-keep class com.google.ai.edge.litertlm.** { *; }
-keep class com.drift.recorder.data.** { *; }
-keep class com.drift.recorder.sync.** { *; }
-keep class com.drift.recorder.ai.ChargingTranscriptionWorker { *; }
-keep class com.drift.recorder.update.ReleaseInfo { *; }
-keep class com.drift.recorder.security.TranscriptionCheckpoint { *; }

# Keep all RoomDatabase & WorkManager ListenableWorker subclasses instantiated via reflection
-keep class * extends androidx.room.RoomDatabase {
    void <init>();
}
-keep public class * extends androidx.work.ListenableWorker {
    public <init>(android.content.Context, androidx.work.WorkerParameters);
}

# Preserve annotations, generics, and file/line numbers so diagnostics stack traces remain actionable
-keepattributes *Annotation*,Signature,SourceFile,LineNumberTable

