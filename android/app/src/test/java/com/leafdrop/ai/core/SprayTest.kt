package com.leafdrop.ai.core

import org.junit.Assert.*
import org.junit.Test

class SprayTest {
    private fun picture() = RgbImage(180,180,IntArray(180*180) {
        val x = it%180-90
        val y = it/180-90
        if (x*x+y*y<=81) 0xf0f0f0 else 0x32781e
    })

    @Test fun autoRoutesLeafAndSideView() {
        val leaf = picture()
        val grey = RgbImage(180,180,IntArray(32400) { 0x999999 })
        assertTrue(PhotoMode.AUTO.useSpray(leaf))
        assertFalse(PhotoMode.AUTO.useSpray(grey))
        assertTrue(PhotoMode.SPRAY.useSpray(grey))
        assertFalse(PhotoMode.ANGLE.useSpray(leaf))
    }

    @Test fun diskAndScale() {
        val r = SprayDetector(picture()).scan()
        val stats = r.summary(emptySet())
        assertEquals(32400,r.leafArea)
        assertEquals(253,stats.spots.single().area)
        assertEquals(25300.0/32400,stats.cover,1e-7)
        assertEquals(1.8,stats.sizes(10.0).first(),0.05)
        assertEquals(9,stats.cells.size)
        assertTrue(r.csv(stats,0.0).contains("1,253,90.0,90.0"))
        assertTrue(SprayDetector(picture()).scan(minimum=254).spots.isEmpty())
    }

    @Test fun reviewIsReversible() {
        val r = SprayDetector(picture()).scan()
        assertEquals(0.0,r.summary(setOf(1)).cover,0.0)
        assertNull(r.summary(setOf(1)).cv)
        assertEquals(1,r.summary(emptySet()).spots.size)
    }

    @Test(expected=IllegalArgumentException::class)
    fun noLeaf() { SprayDetector(RgbImage(120,120,IntArray(14400))).scan() }
}
