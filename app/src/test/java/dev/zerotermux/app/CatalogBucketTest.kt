package dev.zerotermux.app

import dev.zerotermux.environment.Distribution
import org.junit.Assert.assertEquals
import org.junit.Test

/** The catalog `distribution` id to icon bucket mapping; unknown ids share the generic one. */
class CatalogBucketTest {

    @Test
    fun catalogIdsMapToTheirBuckets() {
        assertEquals(Distribution.Debian, catalogBucket("debian"))
        assertEquals(Distribution.Kali, catalogBucket("kali"))
        assertEquals(Distribution.Arch, catalogBucket("archlinux"))
        assertEquals(Distribution.Rocky, catalogBucket("rockylinux"))
        assertEquals(Distribution.OpenSuse, catalogBucket("opensuse"))
        assertEquals(Distribution.OpenEuler, catalogBucket("openeuler"))
        assertEquals(Distribution.Void, catalogBucket("voidlinux"))
        assertEquals(Distribution.Termux, catalogBucket("termux"))
    }

    @Test
    fun unknownIdsFallIntoOther() {
        assertEquals(Distribution.Other, catalogBucket("linuxmint"))
        assertEquals(Distribution.Other, catalogBucket(""))
    }
}
