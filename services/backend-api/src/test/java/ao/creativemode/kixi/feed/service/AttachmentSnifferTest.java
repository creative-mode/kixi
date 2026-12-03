package ao.creativemode.kixi.feed.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import ao.creativemode.kixi.shared.exception.ApiException;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.Map;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;

/** The type of an attachment comes from its bytes: the name and the declared type never decide (kixi#678). */
class AttachmentSnifferTest {

    static byte[] pad(byte[] head, int total) {
        byte[] out = new byte[Math.max(total, head.length)];
        System.arraycopy(head, 0, out, 0, head.length);
        return out;
    }

    static byte[] bytes(int... values) {
        byte[] out = new byte[values.length];
        for (int i = 0; i < values.length; i++) {
            out[i] = (byte) values[i];
        }
        return out;
    }

    static byte[] zip(Map<String, String> entries) {
        try (ByteArrayOutputStream out = new ByteArrayOutputStream(); ZipOutputStream zip = new ZipOutputStream(out)) {
            for (var entry : entries.entrySet()) {
                zip.putNextEntry(new ZipEntry(entry.getKey()));
                zip.write(entry.getValue().getBytes(StandardCharsets.UTF_8));
                zip.closeEntry();
            }
            zip.finish();
            return out.toByteArray();
        } catch (IOException e) {
            throw new IllegalStateException(e);
        }
    }

    static byte[] png() {
        // A real 1x1 PNG so the header-based size check can read it.
        return java.util.Base64.getDecoder().decode(
                "iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAYAAAAfFcSJAAAADUlEQVR42mNk+M9QDwADhgGAWjR9awAAAABJRU5ErkJggg==");
    }

    private static void assertUnsupported(byte[] content, String name) {
        assertThatThrownBy(() -> AttachmentSniffer.detect(content, name))
                .isInstanceOfSatisfying(ApiException.class,
                        e -> assertThat(e.getStatus()).isEqualTo(HttpStatus.UNSUPPORTED_MEDIA_TYPE));
    }

    @Test
    void anImageIsRecognisedByItsBytesWhateverItIsCalled() {
        var detected = AttachmentSniffer.detect(png(), "holiday.pdf");
        assertThat(detected.kind()).isEqualTo("IMAGE");
        assertThat(detected.mimeType()).isEqualTo("image/png");
        assertThat(detected.extension()).isEqualTo("png");
    }

    @Test
    void aGifIsAnImage() {
        byte[] gif = pad(bytes('G', 'I', 'F', '8', '9', 'a', 4, 0, 4, 0), 32);
        assertThat(AttachmentSniffer.detect(gif, "a.gif").mimeType()).isEqualTo("image/gif");
    }

    @Test
    void aGifThatDecodesToHugeDimensionsIsRefused() {
        byte[] gif = pad(bytes('G', 'I', 'F', '8', '9', 'a', 0xFF, 0xFF, 0xFF, 0xFF), 32);
        assertThatThrownBy(() -> AttachmentSniffer.detect(gif, "a.gif")).isInstanceOf(ApiException.class);
    }

    @Test
    void mp4MovAndWebmAreVideos() {
        byte[] mp4 = pad(bytes(0, 0, 0, 24, 'f', 't', 'y', 'p', 'i', 's', 'o', 'm'), 64);
        byte[] mov = pad(bytes(0, 0, 0, 20, 'f', 't', 'y', 'p', 'q', 't', ' ', ' '), 64);
        byte[] webm = pad(bytes(0x1A, 0x45, 0xDF, 0xA3, 0x9F, 0x42, 0x82, 0x84, 'w', 'e', 'b', 'm'), 64);
        assertThat(AttachmentSniffer.detect(mp4, "x.mp4").mimeType()).isEqualTo("video/mp4");
        assertThat(AttachmentSniffer.detect(mov, "x.mov").mimeType()).isEqualTo("video/quicktime");
        assertThat(AttachmentSniffer.detect(webm, "x.webm").mimeType()).isEqualTo("video/webm");
        assertThat(AttachmentSniffer.detect(mp4, "x.mp4").kind()).isEqualTo("VIDEO");
    }

    @Test
    void anAudioOrPhotoBrandInTheMp4ContainerIsNotAVideo() {
        assertUnsupported(pad(bytes(0, 0, 0, 24, 'f', 't', 'y', 'p', 'M', '4', 'A', ' '), 64), "x.m4a");
        assertUnsupported(pad(bytes(0, 0, 0, 24, 'f', 't', 'y', 'p', 'h', 'e', 'i', 'c'), 64), "x.mp4");
    }

    @Test
    void matroskaIsNotWebm() {
        assertUnsupported(pad(bytes(0x1A, 0x45, 0xDF, 0xA3, 0x9F, 0x42, 0x82, 0x88, 'm', 'a', 't', 'r', 'o', 's', 'k', 'a'), 64), "x.webm");
    }

    @Test
    void aCleanPdfIsAFileAndOneWithScriptIsRefused() {
        byte[] pdf = "%PDF-1.4\n1 0 obj << /Type /Page >> endobj\n%%EOF".getBytes(StandardCharsets.ISO_8859_1);
        assertThat(AttachmentSniffer.detect(pdf, "a.pdf").mimeType()).isEqualTo("application/pdf");
        byte[] active = "%PDF-1.4\n1 0 obj << /Type /Page /JavaScript (app.alert(1)) >> endobj".getBytes(StandardCharsets.ISO_8859_1);
        assertUnsupported(active, "a.pdf");
    }

    @Test
    void officeAndOpenDocumentFilesAreToldApartByTheirEntries() {
        assertThat(AttachmentSniffer.detect(zip(Map.of("[Content_Types].xml", "<x/>", "word/document.xml", "<w/>")), "a.docx").extension()).isEqualTo("docx");
        assertThat(AttachmentSniffer.detect(zip(Map.of("[Content_Types].xml", "<x/>", "xl/workbook.xml", "<w/>")), "a.bin").extension()).isEqualTo("xlsx");
        assertThat(AttachmentSniffer.detect(zip(Map.of("[Content_Types].xml", "<x/>", "ppt/presentation.xml", "<w/>")), "a.zip").extension()).isEqualTo("pptx");
    }

    @Test
    void anOpenDocumentFileIsRecognisedByItsMimetypeEntry() {
        java.util.LinkedHashMap<String, String> entries = new java.util.LinkedHashMap<>();
        entries.put("mimetype", "application/vnd.oasis.opendocument.text");
        entries.put("content.xml", "<x/>");
        // ZipOutputStream deflates; ODF needs the first entry stored, so build it by hand.
        byte[] stored = storedFirstEntry("mimetype", "application/vnd.oasis.opendocument.text");
        assertThat(AttachmentSniffer.detect(stored, "a.odt").extension()).isEqualTo("odt");
    }

    static byte[] storedFirstEntry(String name, String content) {
        try (ByteArrayOutputStream out = new ByteArrayOutputStream(); ZipOutputStream zip = new ZipOutputStream(out)) {
            ZipEntry entry = new ZipEntry(name);
            byte[] data = content.getBytes(StandardCharsets.US_ASCII);
            entry.setMethod(ZipEntry.STORED);
            entry.setSize(data.length);
            entry.setCompressedSize(data.length);
            java.util.zip.CRC32 crc = new java.util.zip.CRC32();
            crc.update(data);
            entry.setCrc(crc.getValue());
            zip.putNextEntry(entry);
            zip.write(data);
            zip.closeEntry();
            zip.finish();
            return out.toByteArray();
        } catch (IOException e) {
            throw new IllegalStateException(e);
        }
    }

    @Test
    void aPlainZipIsAFileButOneWithAProgramInsideIsNot() {
        assertThat(AttachmentSniffer.detect(zip(Map.of("notes/a.txt", "hi")), "work.zip").mimeType()).isEqualTo("application/zip");
        assertUnsupported(zip(Map.of("setup.exe", "MZ")), "work.zip");
        assertUnsupported(zip(Map.of("a/run.SH", "#!/bin/sh")), "work.zip");
    }

    @Test
    void anOfficeFileWithMacrosIsRefused() {
        assertUnsupported(zip(Map.of("[Content_Types].xml", "<x/>", "word/document.xml", "<w/>", "word/vbaProject.bin", "x")), "a.docm");
    }

    @Test
    void aZipWithAPathThatLeavesTheFolderIsRefused() {
        assertUnsupported(zip(Map.of("../evil.txt", "x")), "a.zip");
    }

    @Test
    void aTruncatedZipIsRefused() {
        byte[] whole = zip(Map.of("a.txt", "hello hello hello"));
        byte[] cut = java.util.Arrays.copyOf(whole, whole.length - 30);
        assertUnsupported(cut, "a.zip");
    }

    @Test
    void textIsAcceptedOnlyAsTxtOrCsvAndOnlyWhenItIsReallyText() {
        byte[] text = "nome;nota\nAna;18\n".getBytes(StandardCharsets.UTF_8);
        assertThat(AttachmentSniffer.detect(text, "notas.csv").mimeType()).isEqualTo("text/csv");
        assertThat(AttachmentSniffer.detect(text, "notas.txt").mimeType()).isEqualTo("text/plain");
        assertUnsupported(text, "notas.html");
        assertUnsupported(text, "notas");
        assertUnsupported(pad("abcdefghijkl".getBytes(StandardCharsets.UTF_8), 40), "a.txt");
    }

    @Test
    void executablesScriptsSvgHtmlAndOldOfficeAreRefusedWhateverTheyAreCalled() {
        assertUnsupported(pad(bytes('M', 'Z', 0x90, 0), 64), "photo.png");
        assertUnsupported(pad(bytes(0x7F, 'E', 'L', 'F', 2, 1, 1, 0), 64), "photo.jpg");
        assertUnsupported("#!/bin/sh\necho hi\n".getBytes(StandardCharsets.UTF_8), "run.sh");
        // A script renamed .txt is only text: it is delivered as text/plain, as a download, and never run.
        assertThat(AttachmentSniffer.detect("#!/bin/sh\necho hi\n".getBytes(StandardCharsets.UTF_8), "run.txt").mimeType()).isEqualTo("text/plain");
        assertUnsupported("<svg xmlns='http://www.w3.org/2000/svg'><script>alert(1)</script></svg>".getBytes(StandardCharsets.UTF_8), "a.svg");
        assertUnsupported("<html><script>alert(1)</script></html>".getBytes(StandardCharsets.UTF_8), "a.html");
        assertUnsupported(pad(bytes(0xD0, 0xCF, 0x11, 0xE0, 0xA1, 0xB1, 0x1A, 0xE1), 600), "a.doc");
    }

    @Test
    void anEmptyOrTinyFileIsRefused() {
        assertUnsupported(new byte[0], "a.png");
        assertUnsupported(new byte[5], "a.png");
    }
}
