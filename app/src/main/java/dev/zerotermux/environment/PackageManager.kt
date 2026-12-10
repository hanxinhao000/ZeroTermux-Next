package dev.zerotermux.environment

/**
 * The package manager behind each distribution bucket: [refresh], [install] and [upgrade]
 * are the command lines the mock assistant scripts (one per action, non-interactive), and
 * [tool] is the command's own name the real assistant is told so it writes working commands.
 * [of] is the only distribution-to-manager table; it answers null for [Distribution.Other]
 * and an unknown system and each caller picks its own fallback. It lives in this package so
 * the plugin layer can name the same managers in `requires.commands[].packages` keys.
 */
internal enum class PackageManager(
    val tool: String,
    val refresh: String,
    val install: String,
    val upgrade: String,
) {
    Apt("apt", "sudo apt update", "sudo apt install -y", "sudo apt upgrade -y"),
    Apk("apk", "apk update", "apk add", "apk upgrade"),
    Pkg("pkg", "pkg update", "pkg install -y", "pkg upgrade -y"),
    Pacman("pacman", "sudo pacman -Sy", "sudo pacman -S --noconfirm", "sudo pacman -Su --noconfirm"),
    Dnf("dnf", "sudo dnf makecache", "sudo dnf install -y", "sudo dnf upgrade -y"),
    Zypper("zypper", "sudo zypper refresh", "sudo zypper install -y", "sudo zypper upgrade -y"),
    XbpsInstall("xbps-install", "sudo xbps-install -S", "sudo xbps-install -S -y", "sudo xbps-install -Syu"),
    ;

    /** The key a plugin manifest uses for this manager in `requires.commands[].packages`. */
    val manifestKey: String get() = if (this == XbpsInstall) "xbps" else tool

    companion object {
        fun of(distribution: Distribution?): PackageManager? = when (distribution) {
            Distribution.Alpine -> Apk
            Distribution.Termux -> Pkg
            // apt also covers Kali, which is Debian-based.
            Distribution.Debian, Distribution.Ubuntu, Distribution.Kali -> Apt
            Distribution.Arch -> Pacman
            Distribution.Fedora, Distribution.Rocky, Distribution.OpenEuler -> Dnf
            Distribution.OpenSuse -> Zypper
            Distribution.Void -> XbpsInstall
            Distribution.Other, null -> null
        }
    }
}
