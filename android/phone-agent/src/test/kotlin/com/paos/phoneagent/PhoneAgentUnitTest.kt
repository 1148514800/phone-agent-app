package com.paos.phoneagent

import com.paos.protocol.AapConstants
import org.junit.Assert.assertEquals
import org.junit.Test

class PhoneAgentUnitTest {
    @Test
    fun targetsAapV01() {
        assertEquals("0.1", AapConstants.PROTOCOL_VERSION)
    }
}
