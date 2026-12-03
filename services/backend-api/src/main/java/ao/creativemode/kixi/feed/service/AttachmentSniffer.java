package ao.creativemode.kixi.feed.service;

import ao.creativemode.kixi.feed.model.PostAttachment;
import ao.creativemode.kixi.shared.exception.ApiException;
import ao.creativemode.kixi.shared.storage.UploadSniffer;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Optional;
import java.util.Set;
import org.springframework.http.HttpStatus;

/**
 * What a post attachment really is (kixi#678): decided by the bytes, never by the file name or by the
 * {@code Content-Type} the client sent. Only a short list of formats is accepted; anything else (an
 * executable, a script, an SVG or HTML page, an old OLE {@code .doc}/{@code .xls} that can carry macros,
 * an archive that holds a program) is a 415.
 *
 * <p>Images and PDFs reuse {@link UploadSniffer} (pixel bomb check, no active content in a PDF). A zip is
 * read only through its central directory, so nothing is inflated: its entry names say whether it is an
 * Office or OpenDocument file, whether it carries macros and whether it hides a program.</p>
 */
public final class AttachmentSniffer {

    /** One accepted format: the kind of attachment, the type served back and the extension the name ends in. */
    public record Detected(String kind, String mimeType, String extension) { }

    /** What a zip must not contain: the file would run on the reader's machine once unpacked. */
    static final Set<String> EXECUTABLE_EXTENSIONS = Set.of(
            "exe", "dll", "bat", "cmd", "com", "scr", "msi", "msp", "ps1", "psm1", "vbs", "vbe", "js", "jse", "wsf", "wsh",
            "jar", "apk", "app", "dmg", "sh", "bash", "lnk", "hta", "cpl", "reg", "pif", "gadget", "appimage", "iso");

    /** Brands of an ISO base media file that hold video (a {@code M4A }, {@code heic} or {@code avif} brand does not). */
    private static final Set<String> MP4_BRANDS = Set.of(
            "isom", "iso2", "iso4", "iso5", "iso6", "mp41", "mp42", "avc1", "M4V ", "M4VH", "M4VP", "dash", "MSNV",
            "3gp4", "3gp5", "3gp6", "3g2a");

    private static final int ZIP_MAX_ENTRIES = 5000;

    private AttachmentSniffer() { }

    /**
     * @param bytes        the whole file
     * @param declaredName the name the client gave; used only to tell text from text (a {@code .csv} from a
     *                     {@code .txt}), since plain text has no signature. It never widens what is accepted.
     */
    public static Detected detect(byte[] bytes, String declaredName) {
        if (bytes == null || bytes.length < 12) {
            throw unsupported("The file is empty or too small to be recognised.");
        }
        Optional<UploadSniffer.Kind> image = UploadSniffer.detect(bytes);
        if (image.isPresent()) {
            return fromImageOrPdf(image.get(), bytes);
        }
        if (startsWith(bytes, "GIF87a") || startsWith(bytes, "GIF89a")) {
            long pixels = (long) le16(bytes, 6) * le16(bytes, 8);
            requirePixels(pixels);
            return new Detected(PostAttachment.IMAGE, "image/gif", "gif");
        }
        if (bytes[4] == 'f' && bytes[5] == 't' && bytes[6] == 'y' && bytes[7] == 'p') {
            String brand = new String(bytes, 8, 4, StandardCharsets.ISO_8859_1);
            if (brand.equals("qt  ")) {
                return new Detected(PostAttachment.VIDEO, "video/quicktime", "mov");
            }
            if (MP4_BRANDS.contains(brand)) {
                return new Detected(PostAttachment.VIDEO, "video/mp4", "mp4");
            }
            throw unsupported("Only MP4, MOV and WebM videos are accepted.");
        }
        if ((bytes[0] & 0xFF) == 0x1A && (bytes[1] & 0xFF) == 0x45 && (bytes[2] & 0xFF) == 0xDF && (bytes[3] & 0xFF) == 0xA3) {
            // Matroska and WebM share the container; only the doctype tells them apart.
            String head = new String(bytes, 0, Math.min(bytes.length, 64), StandardCharsets.ISO_8859_1);
            if (head.contains("webm")) {
                return new Detected(PostAttachment.VIDEO, "video/webm", "webm");
            }
            throw unsupported("Only MP4, MOV and WebM videos are accepted.");
        }
        if (bytes[0] == 'P' && bytes[1] == 'K' && bytes[2] == 3 && bytes[3] == 4) {
            return zip(bytes);
        }
        return text(bytes, declaredName).orElseThrow(() -> unsupported(
                "This file type is not accepted. Send an image, a video, a PDF, an Office or OpenDocument file, a zip, a txt or a csv."));
    }

    private static Detected fromImageOrPdf(UploadSniffer.Kind kind, byte[] bytes) {
        if (kind == UploadSniffer.Kind.PDF) {
            UploadSniffer.requireSafe(kind, bytes, UploadSniffer.MAX_SAFE_IMAGE_PIXELS, 10_000);
            return new Detected(PostAttachment.FILE, kind.mimeType(), kind.extension());
        }
        UploadSniffer.requireSafe(kind, bytes, UploadSniffer.MAX_SAFE_IMAGE_PIXELS, 1);
        return new Detected(PostAttachment.IMAGE, kind.mimeType(), kind.extension());
    }

    // ---- zip family ----------------------------------------------------------------------------

    private static Detected zip(byte[] bytes) {
        List<String> names = zipNames(bytes);
        for (String name : names) {
            String lower = name.toLowerCase(Locale.ROOT);
            if (lower.contains("..\\") || lower.startsWith("../") || lower.contains("/../") || lower.startsWith("/")) {
                throw unsupported("The zip has entries with unsafe paths.");
            }
            int dot = lower.lastIndexOf('.');
            if (dot >= 0 && EXECUTABLE_EXTENSIONS.contains(lower.substring(dot + 1))) {
                throw unsupported("The zip contains a program or a script, which cannot be shared.");
            }
            if (lower.endsWith("vbaproject.bin")) {
                throw unsupported("Files with macros are not accepted. Save the document without macros.");
            }
        }
        if (names.contains("[Content_Types].xml")) {
            if (names.stream().anyMatch(n -> n.startsWith("word/"))) {
                return new Detected(PostAttachment.FILE,
                        "application/vnd.openxmlformats-officedocument.wordprocessingml.document", "docx");
            }
            if (names.stream().anyMatch(n -> n.startsWith("xl/"))) {
                return new Detected(PostAttachment.FILE,
                        "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet", "xlsx");
            }
            if (names.stream().anyMatch(n -> n.startsWith("ppt/"))) {
                return new Detected(PostAttachment.FILE,
                        "application/vnd.openxmlformats-officedocument.presentationml.presentation", "pptx");
            }
        }
        String odf = odfMimetype(bytes);
        if (odf != null) {
            return switch (odf) {
                case "application/vnd.oasis.opendocument.text" -> new Detected(PostAttachment.FILE, odf, "odt");
                case "application/vnd.oasis.opendocument.spreadsheet" -> new Detected(PostAttachment.FILE, odf, "ods");
                case "application/vnd.oasis.opendocument.presentation" -> new Detected(PostAttachment.FILE, odf, "odp");
                default -> new Detected(PostAttachment.FILE, "application/zip", "zip");
            };
        }
        return new Detected(PostAttachment.FILE, "application/zip", "zip");
    }

    /** The entry names from the central directory, without inflating anything. */
    static List<String> zipNames(byte[] b) {
        int eocd = -1;
        for (int i = b.length - 22; i >= Math.max(0, b.length - 22 - 65_535); i--) {
            if (b[i] == 'P' && b[i + 1] == 'K' && b[i + 2] == 5 && b[i + 3] == 6) {
                eocd = i;
                break;
            }
        }
        if (eocd < 0) {
            throw unsupported("The zip is damaged.");
        }
        int total = le16(b, eocd + 10);
        long cdOffset = le32(b, eocd + 16);
        if (total == 0xFFFF || cdOffset == 0xFFFFFFFFL) {
            throw unsupported("Zip64 archives are not accepted.");
        }
        if (total > ZIP_MAX_ENTRIES) {
            throw unsupported("The zip has too many files.");
        }
        List<String> names = new ArrayList<>();
        int at = (int) cdOffset;
        for (int i = 0; i < total; i++) {
            if (at < 0 || at + 46 > b.length || le32(b, at) != 0x02014b50L) {
                throw unsupported("The zip is damaged.");
            }
            int nameLength = le16(b, at + 28);
            int extra = le16(b, at + 30);
            int comment = le16(b, at + 32);
            if (at + 46 + nameLength > b.length) {
                throw unsupported("The zip is damaged.");
            }
            int flags = le16(b, at + 8);
            names.add(new String(b, at + 46, nameLength, (flags & 0x800) != 0 ? StandardCharsets.UTF_8 : StandardCharsets.ISO_8859_1));
            at += 46 + nameLength + extra + comment;
        }
        return names;
    }

    /** OpenDocument keeps its type in a first, stored entry called {@code mimetype}. */
    private static String odfMimetype(byte[] b) {
        if (b.length < 30 || le32(b, 0) != 0x04034b50L || le16(b, 8) != 0) {
            return null;
        }
        int nameLength = le16(b, 26);
        int extra = le16(b, 28);
        long size = le32(b, 22);
        int start = 30 + nameLength + extra;
        if (nameLength != 8 || !new String(b, 30, 8, StandardCharsets.ISO_8859_1).equals("mimetype")
                || size > 100 || start + size > b.length) {
            return null;
        }
        return new String(b, start, (int) size, StandardCharsets.US_ASCII).trim();
    }

    // ---- text ----------------------------------------------------------------------------------

    /** Plain text has no signature: it is text when it decodes as UTF-8 with no control bytes, and only for a {@code .txt}/{@code .csv} name. */
    private static Optional<Detected> text(byte[] bytes, String declaredName) {
        String ext = extensionOf(declaredName);
        if (!ext.equals("txt") && !ext.equals("csv")) {
            return Optional.empty();
        }
        try {
            var decoder = StandardCharsets.UTF_8.newDecoder()
                    .onMalformedInput(CodingErrorAction.REPORT).onUnmappableCharacter(CodingErrorAction.REPORT);
            String decoded = decoder.decode(ByteBuffer.wrap(bytes)).toString();
            for (int i = 0; i < decoded.length(); i++) {
                char c = decoded.charAt(i);
                if (c < 0x20 && c != '\n' && c != '\r' && c != '\t') {
                    return Optional.empty();
                }
            }
        } catch (CharacterCodingException notText) {
            return Optional.empty();
        }
        return Optional.of(new Detected(PostAttachment.FILE, ext.equals("csv") ? "text/csv" : "text/plain", ext));
    }

    static String extensionOf(String name) {
        if (name == null) {
            return "";
        }
        String n = name.substring(Math.max(name.lastIndexOf('/'), name.lastIndexOf('\\')) + 1);
        int dot = n.lastIndexOf('.');
        return dot < 0 ? "" : n.substring(dot + 1).toLowerCase(Locale.ROOT);
    }

    // ---- helpers -------------------------------------------------------------------------------

    private static void requirePixels(long pixels) {
        if (pixels > UploadSniffer.MAX_SAFE_IMAGE_PIXELS) {
            throw new ApiException(HttpStatus.BAD_REQUEST, "Bad Request",
                    "The image is too large to read: " + pixels + " pixels", "IMAGE_TOO_LARGE");
        }
    }

    private static boolean startsWith(byte[] b, String prefix) {
        for (int i = 0; i < prefix.length(); i++) {
            if (b[i] != (byte) prefix.charAt(i)) {
                return false;
            }
        }
        return true;
    }

    private static int le16(byte[] b, int at) {
        return ByteBuffer.wrap(b, at, 2).order(ByteOrder.LITTLE_ENDIAN).getShort() & 0xFFFF;
    }

    private static long le32(byte[] b, int at) {
        return ByteBuffer.wrap(b, at, 4).order(ByteOrder.LITTLE_ENDIAN).getInt() & 0xFFFFFFFFL;
    }

    private static ApiException unsupported(String detail) {
        return new ApiException(HttpStatus.UNSUPPORTED_MEDIA_TYPE, "Unsupported Media Type", detail, "ATTACHMENT_TYPE_UNSUPPORTED");
    }
}
