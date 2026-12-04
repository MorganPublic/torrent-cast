# The torrent engine's native part calls back into these classes by name.
-keep class org.libtorrent4j.swig.** { *; }
-keep class org.libtorrent4j.** { *; }

# The VPN engine's native part does the same.
-keep class com.wireguard.** { *; }
# Notes for a compiler that the library carries; nothing of them is needed in the app.
-dontwarn javax.annotation.Nonnull
-dontwarn javax.annotation.meta.TypeQualifierDefault
