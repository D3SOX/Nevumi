import me.d3sox.nevumi.visualizer.ProjectMNative;
import java.nio.file.Files;
import java.nio.file.Path;
public class VisualizerProbe {
    public static void main(String[] args) throws Exception {
        var preset = Files.createTempFile("nevumi-visualizer-", ".milk");
        Files.writeString(preset, "[preset00]\nfDecay=0.9\nnWaveMode=1\nfWaveAlpha=1\nwave_r=1\nwave_g=0.5\nwave_b=0.2\n");
        var nativeApi = ProjectMNative.INSTANCE;
        nativeApi.initialize();
        long handle = nativeApi.create(320, 240, true, preset.getParent().toString());
        try {
            nativeApi.loadPreset(handle, preset.toFile(), false);
            float[] pcm = new float[2048];
            for (int i = 0; i < pcm.length; i++) pcm[i] = (float)Math.sin((i / 2) * 0.1) * 0.7f;
            for (int frame = 0; frame < 12; frame++) {
                nativeApi.render(handle, pcm, 320, 240, true);
                Thread.sleep(33);
            }
            byte[] pixels = nativeApi.pixels(handle);
            int colored = 0;
            for (int i = 0; i < pixels.length; i += 4)
                if ((pixels[i] & 255) + (pixels[i + 1] & 255) + (pixels[i + 2] & 255) > 30) colored++;
            if (colored < 50) throw new AssertionError("The packaged visualizer rendered no audio");
            System.out.println("Packaged MilkDrop ready");
        } finally { nativeApi.destroy(handle); Files.delete(preset); }
    }
}
