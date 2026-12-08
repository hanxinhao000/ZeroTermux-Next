# The JCA creates these by the class names Ed25519Provider registers, so R8 must keep the
# classes and their no-argument constructors.
-keep class dev.zerotermux.ssh.data.Ed25519PublicKeyFactory { <init>(); }
-keep class dev.zerotermux.ssh.data.Ed25519VerifySignature { <init>(); }
