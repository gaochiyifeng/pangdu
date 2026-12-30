import com.google.zxing.BinaryBitmap;
import com.google.zxing.RGBLuminanceSource;
import com.google.zxing.common.HybridBinarizer;
import com.google.zxing.qrcode.QRCodeReader;
import java.awt.image.BufferedImage;
import java.nio.file.Files;
import java.nio.file.Path;
import javax.imageio.ImageIO;

public final class Decode {
    public static void main(String[] args) throws Exception {
        Path directory = Path.of(args[0]);
        for (String id : new String[]{"lan", "pinned", "ipv6", "dns", "screen", "desktop", "native-home"}) {
            String fixture = id.equals("screen") || id.equals("desktop") || id.equals("native-home") ? "pinned" : id;
            String expected = Files.readString(directory.resolve(fixture + ".json"));
            BufferedImage image = ImageIO.read(directory.resolve(id + ".png").toFile());
            int w = image.getWidth(), h = image.getHeight();
            var source = new RGBLuminanceSource(w, h, image.getRGB(0, 0, w, h, null, 0, w));
            var decoded = new QRCodeReader().decode(new BinaryBitmap(new HybridBinarizer(source))).getText();
            if (decoded.startsWith("\ufeff") || !decoded.equals(expected))
                throw new AssertionError("Bad UTF-8, BOM, or mismatched payload in " + id);
            System.out.println("ZXing PASS: " + id + " " + w + " x " + h);
        }
    }
}
