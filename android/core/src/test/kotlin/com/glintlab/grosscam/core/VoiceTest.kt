package com.glintlab.grosscam.core

import kotlin.test.Test
import kotlin.test.assertEquals

class VoiceTest {
    @Test fun projects() {
        assertEquals(Voice.Command.Project("22-222"), Voice.parse("project 22 222"))
        assertEquals(Voice.Command.Project("26-436"), Voice.parse("Project number is 26-436."))
        assertEquals(Voice.Command.Project("26-436"), Voice.parse("26-436"))
    }

    @Test fun samples() {
        assertEquals(Voice.Command.Sample("12345"), Voice.parse("sample ID is 12345"))
        assertEquals(Voice.Command.Sample("12345"), Voice.parse("sample 1 2 3 4 5"))
        assertEquals(Voice.Command.Sample("12345"), Voice.parse("12345"))
        assertEquals(Voice.Command.Sample("G1-58-L"), Voice.parse("sample G1 dash 58 L"))
    }

    @Test fun commands() {
        assertEquals(Voice.Command.Capture, Voice.parse("Take a picture"))
        assertEquals(Voice.Command.Skip, Voice.parse("skip"))
    }
}
