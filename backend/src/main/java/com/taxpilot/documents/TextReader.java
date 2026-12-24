package com.taxpilot.documents;

import java.awt.image.BufferedImage;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import javax.imageio.ImageIO;
import javax.imageio.ImageReader;
import javax.imageio.stream.ImageInputStream;

import org.apache.pdfbox.Loader;
import org.apache.pdfbox.pdmodel.PDDocument;
import org.apache.pdfbox.pdmodel.common.PDRectangle;
import org.apache.pdfbox.pdmodel.encryption.InvalidPasswordException;
import org.apache.pdfbox.rendering.ImageType;
import org.apache.pdfbox.pdmodel.graphics.image.PDImage;
import org.apache.pdfbox.pdmodel.graphics.image.PDImageXObject;
import org.apache.pdfbox.rendering.PDFRenderer;
import org.apache.pdfbox.rendering.PageDrawer;
import org.apache.pdfbox.rendering.PageDrawerParameters;
import org.apache.pdfbox.text.PDFTextStripper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

import com.taxpilot.common.ApiException;
import com.taxpilot.config.TaxpilotProperties;

/**
 * Text of a PDF or picture. Pictures go to the text recognition program named in the server's own settings; nothing
 * from the file or the caller becomes part of the command, and nothing is sent outside this server.
 */
@Component
public class TextReader {

    private static final Logger log = LoggerFactory.getLogger(TextReader.class);
    private static final int MAX_PAGES = 20;
    private static final int MAX_SIDE = 4000;
    private static final int MAX_TEXT = 2_000_000;
    /** An A4 page at 600 dpi has 35 million points. A small file can claim far more and use up the memory. */
    private static final long MAX_POINTS = 60_000_000;
    /** Longest time for one file, and how many scanned files are read at once. */
    private static final Duration MAX_FILE = Duration.ofSeconds(150);
    private static final Semaphore BUSY = new Semaphore(2, true);

    public record Text(String text, boolean scanned) {
    }

    private final List<String> command;
    private final Duration timeout;

    @org.springframework.beans.factory.annotation.Autowired
    public TextReader(TaxpilotProperties props) {
        this(props.ocr() == null ? "" : props.ocr().command(), props.ocr() == null || props.ocr().timeout() == null ? Duration.ofSeconds(60) : props.ocr().timeout());
    }

    TextReader(String command, Duration timeout) {
        this.command = split(command);
        this.timeout = timeout;
    }

    public boolean available() {
        return !command.isEmpty();
    }

    /** {@code contentType} as found by {@link FileTypeDetector}: PDF, PNG or JPEG. */
    public Text read(byte[] data, String contentType) {
        if (!"application/pdf".equals(contentType)) {
            requireAvailable();
            checkSize(data);
            return new Text(inTurn(() -> recognise(data, System.nanoTime() + MAX_FILE.toNanos())), true);
        }
        try (PDDocument pdf = Loader.loadPDF(data)) {
            PDFTextStripper s = new PDFTextStripper();
            s.setSortByPosition(true);
            String text = s.getText(pdf);
            if (!text.isBlank()) return new Text(text, false);
            requireAvailable();
            if (pdf.getNumberOfPages() > MAX_PAGES) throw ApiException.field("file", "A scanned PDF can have at most " + MAX_PAGES + " pages. Split it into parts.");
            return new Text(inTurn(() -> pages(pdf)), true);
        } catch (InvalidPasswordException e) {
            throw ApiException.field("file", "This PDF needs a password. Save a copy without the password and upload that.");
        } catch (IOException e) {
            throw ApiException.field("file", "The PDF could not be read");
        }
    }

    private String pages(PDDocument pdf) throws IOException {
            long until = System.nanoTime() + MAX_FILE.toNanos();
            PDFRenderer renderer = new CarefulRenderer(pdf);
            StringBuilder all = new StringBuilder();
            for (int i = 0; i < pdf.getNumberOfPages(); i++) {
                PDRectangle box = pdf.getPage(i).getCropBox();
                float side = Math.max(1, Math.max(box.getWidth(), box.getHeight()));
                BufferedImage img = renderer.renderImage(i, Math.min(300f / 72f, MAX_SIDE / side), ImageType.GRAY);
                ByteArrayOutputStream png = new ByteArrayOutputStream();
                ImageIO.write(img, "png", png);
                all.append(recognise(png.toByteArray(), until)).append('\n');
            }
            return all.toString();
    }

    private interface Reading {
        String run() throws IOException;
    }

    /** Reading pictures is heavy, so only a few run at once and the others wait a little. */
    private static String inTurn(Reading work) {
        try {
            if (!BUSY.tryAcquire(20, TimeUnit.SECONDS)) throw ApiException.conflict("OCR_BUSY", "Other pictures are being read. Try again in a minute.");
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException(e);
        }
        try {
            return work.run();
        } catch (IOException e) {
            throw ApiException.field("file", "The file could not be read");
        } finally {
            BUSY.release();
        }
    }

    private static void checkPoints(long width, long height) {
        if (width * height > MAX_POINTS) throw ApiException.field("file", "The picture is too large. Scan it at 300 dpi.");
    }

    /** Reads only the header, not the picture itself. */
    private static void checkSize(byte[] data) {
        try (ImageInputStream in = ImageIO.createImageInputStream(new ByteArrayInputStream(data))) {
            var readers = ImageIO.getImageReaders(in);
            if (!readers.hasNext()) throw new IOException("unknown picture");
            ImageReader r = readers.next();
            try {
                r.setInput(in, true, true);
                checkPoints(r.getWidth(0), r.getHeight(0));
            } finally {
                r.dispose();
            }
        } catch (IOException e) {
            throw ApiException.field("file", "The picture could not be read");
        }
    }

    /** Looks at the stated size of each picture on a page before it is unpacked. */
    private static final class CarefulRenderer extends PDFRenderer {
        CarefulRenderer(PDDocument pdf) {
            super(pdf);
        }

        @Override
        protected PageDrawer createPageDrawer(PageDrawerParameters p) throws IOException {
            return new PageDrawer(p) {
                @Override
                public void drawImage(PDImage image) throws IOException {
                    checkPoints(image.getWidth(), image.getHeight());
                    if (image instanceof PDImageXObject x) {
                        if (x.getSoftMask() != null) checkPoints(x.getSoftMask().getWidth(), x.getSoftMask().getHeight());
                        if (x.getMask() != null) checkPoints(x.getMask().getWidth(), x.getMask().getHeight());
                    }
                    super.drawImage(image);
                }
            };
        }
    }

    private void requireAvailable() {
        if (!available()) throw ApiException.field("file", "This file is a scanned picture without text, and reading pictures is not set up on this server.");
    }

    private String recognise(byte[] image, long until) {
        long left = Math.min(timeout.toMillis(), TimeUnit.NANOSECONDS.toMillis(until - System.nanoTime()));
        if (left <= 0) throw ApiException.field("file", "Reading this file took too long. Split it into parts.");
        Process p = null;
        try {
            p = new ProcessBuilder(command).redirectError(ProcessBuilder.Redirect.DISCARD).start();
            Process run = p;
            CompletableFuture<Void> in = CompletableFuture.runAsync(() -> {
                try (OutputStream o = run.getOutputStream()) {
                    o.write(image);
                } catch (IOException e) {
                    log.debug("The text recognition program stopped reading its input");
                }
            }, Thread::startVirtualThread);
            CompletableFuture<byte[]> out = CompletableFuture.supplyAsync(() -> {
                try {
                    return run.getInputStream().readNBytes(MAX_TEXT);
                } catch (IOException e) {
                    return new byte[0];
                }
            }, Thread::startVirtualThread);
            if (!p.waitFor(left, TimeUnit.MILLISECONDS)) throw ApiException.field("file", "Reading this picture took too long. Try a clearer or smaller scan.");
            in.cancel(true);
            if (p.exitValue() != 0) {
                log.warn("The text recognition program ended with code {}", p.exitValue());
                throw ApiException.field("file", "The text in this picture could not be read. Try a clearer scan.");
            }
            return new String(out.get(5, TimeUnit.SECONDS), StandardCharsets.UTF_8);
        } catch (IOException e) {
            log.error("The text recognition program could not be started", e);
            throw ApiException.conflict("OCR_UNAVAILABLE", "The program that reads pictures did not start. Tell the person who runs this server.");
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException(e);
        } catch (java.util.concurrent.ExecutionException | java.util.concurrent.TimeoutException e) {
            throw ApiException.field("file", "The text in this picture could not be read");
        } finally {
            if (p != null) p.destroyForcibly();
        }
    }

    /** Words separated by spaces; double quotes keep a path with spaces together. */
    static List<String> split(String command) {
        List<String> out = new ArrayList<>();
        Matcher m = Pattern.compile("\"([^\"]*)\"|(\\S+)").matcher(command == null ? "" : command);
        while (m.find()) out.add(m.group(1) != null ? m.group(1) : m.group(2));
        return List.copyOf(out);
    }
}
