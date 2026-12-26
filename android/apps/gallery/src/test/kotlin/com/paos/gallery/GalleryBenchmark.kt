package com.paos.gallery

import org.junit.Assert.assertEquals

// Optional host JVM measurements; no wall-time thresholds in ordinary CI.
internal fun <T> compareGalleryImplementations(label: String, expected: T, old: () -> T, current: () -> T) {
    fun time(work: () -> T): Long {
        val start = System.nanoTime()
        val result = work()
        val ns = System.nanoTime() - start
        assertEquals(expected, result)
        return ns
    }
    val before = mutableListOf<Long>()
    val after = mutableListOf<Long>()
    repeat(3) {
        time(old)
        time(current)
    }
    repeat(7) {
        if (it % 2 == 0) {
            before += time(old)
            after += time(current)
        } else {
            after += time(current)
            before += time(old)
        }
    }
    println("$label median_ns_before=${before.sorted()[3]} median_ns_after=${after.sorted()[3]} " +
        "samples_ns_before=$before samples_ns_after=$after")
}
