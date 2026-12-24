import java.awt.image.BufferedImage;
import javax.imageio.ImageIO;

/** Stands in for a text recognition program in tests: checks that it was given a picture, then prints known text. */
public class FakeOcr {
    public static void main(String[] args) throws Exception {
        BufferedImage img = ImageIO.read(System.in);
        if (img == null || img.getWidth() < 50) System.exit(3);
        System.out.println(args.length > 0 && args[0].equals("statement")
                ? "Opening Balance 1,00,000.00\n01/06/2026 UPI RAO TRADERS 25,000.00 1,25,000.00\n02/06/2026 NEFT RENT 15,000.00 1,10,000.00"
                : "SHARMA PAPER MART\nGSTIN: 27AAPFU0939F1ZV\nTax Invoice No: SPM/26-27/118   Date: 05/06/2026\nTaxable Value 10,000.00\nCGST 9% 900.00\nSGST 9% 900.00\nGrand Total 11,800.00");
    }
}
