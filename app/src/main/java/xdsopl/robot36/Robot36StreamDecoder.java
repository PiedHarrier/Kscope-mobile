package xdsopl.robot36;

/** Small streaming adapter for KScope's 19.2 kHz mono PCM frames. */
public final class Robot36StreamDecoder {
    private final PixelBuffer scope = new PixelBuffer(640, 480);
    private final PixelBuffer image = new PixelBuffer(320, 240);
    private final Decoder decoder;
    private long frames;

    public Robot36StreamDecoder(int sampleRate) {
        decoder = new Decoder(scope, image, "Raw", sampleRate);
        decoder.setMode("Robot 36 Color");
    }

    /** Samples are signed 12-bit radio PCM centered at zero. */
    public synchronized boolean push(short[] samples) {
        float[] block = new float[samples.length];
        for (int i = 0; i < samples.length; ++i)
            block[i] = samples[i] / 2048.0f;
        frames += samples.length;
        return decoder.process(block, 0);
    }

    public synchronized int[] snapshot() { return image.pixels.clone(); }
    public synchronized int getLine() { return image.line; }
    public synchronized int getWidth() { return image.width; }
    public synchronized int getHeight() { return image.height; }
    public synchronized long getFrames() { return frames; }
}
