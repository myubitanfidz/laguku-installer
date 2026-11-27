# Keep dynamic/reflection-loaded LAME MP3 encoder classes
-keep class de.sciss.jump3r.** { *; }
-dontwarn javax.sound.sampled.AudioFormat$Encoding
-dontwarn javax.sound.sampled.AudioFormat

# Keep model and data classes under com.laguku.installer
-keep class com.laguku.installer.model.** { *; }
-keep class com.laguku.installer.tagger.AudioTagData { *; }
-keep class com.laguku.installer.installer.ResolvedAudioStream { *; }
-keep class com.laguku.installer.installer.ReplayGainInfo { *; }
-keep class com.laguku.installer.installer.ProcessedAudioResult { *; }
-keep class com.laguku.installer.installer.PcmAudioData { *; }
-keep class com.laguku.installer.installer.SpotifyTrackItem { *; }
-keep class com.laguku.installer.installer.MusicInstallService$SearchCandidate { *; }
-keep class com.laguku.installer.lyrics.LyricLineInput { *; }
-keep class com.laguku.installer.lyrics.LyricMetadata { *; }
-keep class com.laguku.installer.lyrics.SyncedLyricLine { *; }
-keep class com.laguku.installer.lyrics.WordToken { *; }
