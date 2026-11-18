package dev.pocketagent.voice

/**
 * Writes the committed duplex fixtures into `src/test/resources/duplex/`.
 *
 * They are generated, not recorded: the task forbids real recordings, and a fixture whose bytes are
 * reproducible is what makes an acoustic threshold arguable. Run it with
 * `./gradlew :voice:testDebugUnitTest --tests '*TestResourceGenerator*'`; the files are checked in, so
 * the suite itself never writes anything.
 */
class TestResourceGenerator {

    @org.junit.Test
    fun writeFixtures() {
        java.io.File("src/test/resources/duplex").mkdirs()
        write("voiced-1s.wav", AudioFixtures.wavOf(1_000, 0.25))
        write("silence-1s.wav", Wav.encode(AudioFixtures.silence(1_000)))
        write("doubletalk-1s.wav", Wav.encode(AudioFixtures.speechOverEcho(1_000, near = 0.4, far = 0.08)))
        write("echo-1s.wav", Wav.encode(AudioFixtures.echo(1_000, 0.08)))
    }

    private fun write(name: String, bytes: ByteArray) {
        val file = java.io.File("src/test/resources/duplex/$name")
        file.writeBytes(bytes)
        org.junit.Assert.assertTrue("$name must be a valid WAV", Wav.decode(bytes).pcm.isNotEmpty())
    }
}
