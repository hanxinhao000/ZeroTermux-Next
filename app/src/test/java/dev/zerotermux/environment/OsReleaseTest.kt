package dev.zerotermux.environment

import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * The os-release parser against the real `/etc/os-release` texts the supported
 * distributions ship: quoted and bare values, comments, `ID_LIKE` word lists and
 * the openEuler capital-E spelling all have to survive unchanged semantics.
 */
class OsReleaseTest {

    @Test
    fun parsesDebian() {
        val info = parseOsReleaseInfo(
            """
            PRETTY_NAME="Debian GNU/Linux 12 (bookworm)"
            NAME="Debian GNU/Linux"
            VERSION_ID="12"
            VERSION="12 (bookworm)"
            VERSION_CODENAME=bookworm
            ID=debian
            HOME_URL="https://www.debian.org/"
            """.trimIndent(),
        )
        assertEquals(OsReleaseInfo("debian", emptyList(), "12"), info)
    }

    @Test
    fun parsesUbuntu() {
        val info = parseOsReleaseInfo(
            """
            PRETTY_NAME="Ubuntu 24.04.1 LTS"
            NAME="Ubuntu"
            VERSION_ID="24.04"
            VERSION="24.04.1 LTS (Noble Numbat)"
            VERSION_CODENAME=noble
            ID=ubuntu
            ID_LIKE=debian
            HOME_URL="https://www.ubuntu.com/"
            """.trimIndent(),
        )
        assertEquals(OsReleaseInfo("ubuntu", listOf("debian"), "24.04"), info)
    }

    @Test
    fun parsesKali() {
        val info = parseOsReleaseInfo(
            """
            PRETTY_NAME="Kali GNU/Linux Rolling"
            NAME="Kali GNU/Linux"
            ID=kali
            ID_LIKE=debian
            VERSION="2025.1"
            VERSION_ID="2025.1"
            """.trimIndent(),
        )
        assertEquals(OsReleaseInfo("kali", listOf("debian"), "2025.1"), info)
    }

    @Test
    fun parsesFedora() {
        val info = parseOsReleaseInfo(
            """
            NAME=Fedora
            VERSION="41 (Forty One)"
            ID=fedora
            VERSION_ID=41
            PRETTY_NAME="Fedora Linux 41 (Forty One)"
            ANSI_COLOR="0;38;2;60;110;180"
            """.trimIndent(),
        )
        assertEquals(OsReleaseInfo("fedora", emptyList(), "41"), info)
    }

    @Test
    fun parsesRocky() {
        val info = parseOsReleaseInfo(
            """
            NAME="Rocky Linux"
            VERSION="9.4 (Blue Onyx)"
            ID="rocky"
            ID_LIKE="rhel centos fedora"
            VERSION_ID="9.4"
            PRETTY_NAME="Rocky Linux 9.4 (Blue Onyx)"
            """.trimIndent(),
        )
        assertEquals(OsReleaseInfo("rocky", listOf("rhel", "centos", "fedora"), "9.4"), info)
    }

    @Test
    fun parsesArchArm() {
        // Arch Linux ARM's os-release spells the id archarm, not arch.
        val info = parseOsReleaseInfo(
            """
            NAME="Arch Linux ARM"
            ID=archarm
            BUILD_ID=rolling
            ANSI_COLOR="38;2;23;147;209"
            HOME_URL="https://archlinuxarm.org/"
            """.trimIndent(),
        )
        assertEquals(OsReleaseInfo("archarm", emptyList(), null), info)
    }

    @Test
    fun parsesOpenSuseLeap() {
        val info = parseOsReleaseInfo(
            """
            NAME="openSUSE Leap"
            VERSION="15.6"
            ID="opensuse-leap"
            ID_LIKE="suse opensuse"
            VERSION_ID="15.6"
            PRETTY_NAME="openSUSE Leap 15.6"
            """.trimIndent(),
        )
        assertEquals(OsReleaseInfo("opensuse-leap", listOf("suse", "opensuse"), "15.6"), info)
    }

    @Test
    fun parsesVoid() {
        val info = parseOsReleaseInfo(
            """
            NAME="Void Linux"
            ID=void
            VERSION_ID=20241115
            PRETTY_NAME="Void Linux"
            """.trimIndent(),
        )
        assertEquals(OsReleaseInfo("void", emptyList(), "20241115"), info)
    }

    @Test
    fun parsesAlpine() {
        val info = parseOsReleaseInfo(
            """
            NAME="Alpine Linux"
            ID=alpine
            VERSION_ID=3.21.0
            PRETTY_NAME="Alpine Linux v3.21"
            HOME_URL="https://alpinelinux.org/"
            """.trimIndent(),
        )
        assertEquals(OsReleaseInfo("alpine", emptyList(), "3.21.0"), info)
    }

    @Test
    fun parsesOpenEuler() {
        // openEuler capitalizes the E in its ID; matching is case-insensitive.
        val info = parseOsReleaseInfo(
            """
            NAME="openEuler"
            VERSION="22.03 LTS"
            ID="openEuler"
            VERSION_ID="22.03"
            PRETTY_NAME="openEuler 22.03 (LTS-SP4)"
            ANSI_COLOR="0;31"
            """.trimIndent(),
        )
        assertEquals(OsReleaseInfo("openeuler", emptyList(), "22.03"), info)
    }

    @Test
    fun commentsAndRepeatsFollowTheLastAssignment() {
        assertEquals(OsReleaseInfo.EMPTY, parseOsReleaseInfo(""))
        assertEquals(OsReleaseInfo("debian", emptyList(), null), parseOsReleaseInfo("ID=debian"))
        // A line containing # is ignored entirely, and a later assignment wins.
        val info = parseOsReleaseInfo(
            """
            # a comment mentioning ID=wrong
            ID=first
            ID=debian
            ID_LIKE='debian ubuntu'
            """.trimIndent(),
        )
        assertEquals("debian", info.id)
        assertEquals(listOf("debian", "ubuntu"), info.idLike)
    }
}
