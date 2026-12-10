# The JCA creates these by the class names Ed25519Provider registers, so R8 must keep the
# classes and their no-argument constructors.
-keep class dev.zerotermux.ssh.data.Ed25519PublicKeyFactory { <init>(); }
-keep class dev.zerotermux.ssh.data.Ed25519VerifySignature { <init>(); }

# pty.c binds Java_dev_zerotermux_terminal_data_PtyProcess_<method>, so the class name and
# the native method names must survive obfuscation.
-keepclasseswithmembernames class dev.zerotermux.terminal.data.PtyProcess {
    native <methods>;
}

# ids.c FindClass'es dev.zerotermux.runtime.data.GuestGroup to build the array
# AndroidGroups.nativeGroups returns, so the class name and the (gid, name)
# constructor must survive obfuscation.
-keep class dev.zerotermux.runtime.data.GuestGroup {
    <init>(int, java.lang.String);
}

# sshlib's Ed25519Provider registers JCA services under names it builds at run time from
# java.`package`.name ("<package>.Ed25519KeyFactory" and friends), so the package and the
# classes it names must keep their names.
-keep class org.connectbot.sshlib.crypto.ed25519.** { *; }

# TermlibScrollback replaces the emulator's scrollback history by name (termlib has no setting for it).
-keep class org.connectbot.terminal.ScrollbackHistory { <init>(int); }
-keepclassmembers class org.connectbot.terminal.TerminalEmulatorImpl { org.connectbot.terminal.ScrollbackHistory scrollback; }
-keepnames class org.connectbot.terminal.TerminalEmulatorImpl
