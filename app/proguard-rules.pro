-keep class com.skt.tmap.** { *; }
-keep class com.tmapmobility.tmap.** { *; }

# TmapVoiceDuckingGuard: SDK 안내 재생기(media3 ExoPlayer)에 리플렉션으로 Player.Listener 를 단다
-keep interface androidx.media3.common.Player { *; }
-keep interface androidx.media3.common.Player$Listener { *; }
