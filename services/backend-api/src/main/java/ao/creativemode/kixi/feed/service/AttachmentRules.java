package ao.creativemode.kixi.feed.service;

import ao.creativemode.kixi.feed.model.PostAttachment;
import ao.creativemode.kixi.shared.exception.ApiException;
import java.net.IDN;
import java.net.URI;
import java.net.URISyntaxException;
import java.text.Normalizer;
import java.util.List;
import java.util.Locale;
import java.util.regex.Pattern;

/**
 * The limits and the small rules of post attachments (kixi#678). No state and no I/O, so they are tested apart.
 *
 * <p>A link is only stored and shown: the server never fetches it (no preview, no title, no image), so there is
 * nothing to forge a request with (SSRF) and a third party learns nothing about who reads the post.</p>
 */
public final class AttachmentRules {

    public static final long MAX_IMAGE_BYTES = 10L * 1024 * 1024;
    public static final long MAX_VIDEO_BYTES = 20L * 1024 * 1024;
    public static final long MAX_FILE_BYTES = 15L * 1024 * 1024;

    public static final int MAX_PER_POST = 10;
    public static final int MAX_IMAGES = 10;
    public static final int MAX_VIDEOS = 2;
    public static final int MAX_FILES = 5;
    public static final int MAX_LINKS = 5;
    /** Uploads waiting for a post, per account: stops a loop of uploads from filling the storage. */
    public static final int MAX_PENDING_PER_ACCOUNT = 30;

    static final int MAX_NAME = 100;
    static final int MAX_LINK = 500;
    private static final Pattern UNSAFE_NAME_CHARS = Pattern.compile("[^\\p{L}\\p{N} ._()\\-]");
    private static final Pattern HOST_CHARS = Pattern.compile("[a-z0-9]([a-z0-9-]*[a-z0-9])?(\\.[a-z0-9]([a-z0-9-]*[a-z0-9])?)+");

    private AttachmentRules() { }

    /** The biggest file of a kind, in bytes. */
    public static long maxBytes(String kind) {
        return switch (kind) {
            case PostAttachment.IMAGE -> MAX_IMAGE_BYTES;
            case PostAttachment.VIDEO -> MAX_VIDEO_BYTES;
            default -> MAX_FILE_BYTES;
        };
    }

    /** The largest body an upload may have, whatever it turns out to be (the biggest kind). */
    public static long maxUploadBytes() {
        return Math.max(MAX_IMAGE_BYTES, Math.max(MAX_VIDEO_BYTES, MAX_FILE_BYTES));
    }

    /**
     * A name that is safe to show and to put in a download header: no path, no control or direction
     * characters, only letters, digits, spaces and {@code . _ ( ) -}, and always ending in the extension
     * of the type the bytes really are (so {@code invoice.pdf.exe} is never offered as it came).
     */
    public static String sanitizeName(String declared, String extension) {
        String name = declared == null ? "" : Normalizer.normalize(declared, Normalizer.Form.NFC);
        name = name.substring(Math.max(name.lastIndexOf('/'), name.lastIndexOf('\\')) + 1);
        int dot = name.lastIndexOf('.');
        if (dot > 0 && name.length() - dot <= 6) {
            name = name.substring(0, dot);
        }
        // «relatorio.pdf.exe» → «relatorio.pdf», and the real extension is not doubled below.
        if (name.toLowerCase(Locale.ROOT).endsWith("." + extension)) {
            name = name.substring(0, name.length() - extension.length() - 1);
        }
        name = UNSAFE_NAME_CHARS.matcher(name).replaceAll("_");
        name = name.replaceAll("\\.{2,}", ".").replaceAll(" {2,}", " ").trim();
        name = name.replaceAll("^[.\\s]+", "");
        if (name.length() > MAX_NAME - extension.length() - 1) {
            name = name.substring(0, MAX_NAME - extension.length() - 1).trim();
        }
        if (name.isBlank() || name.chars().allMatch(c -> c == '_' || c == '.')) {
            name = "anexo";
        }
        return name + "." + extension;
    }

    /** A link as it is stored: http or https only, no credentials, a real host. Anything else is a 400. */
    public record Link(String url, String domain) { }

    public static Link link(String raw) {
        String value = raw == null ? "" : raw.trim();
        if (value.isEmpty() || value.length() > MAX_LINK || value.chars().anyMatch(c -> c <= 0x20 || c == 0x7F)) {
            throw ApiException.badRequest("A link must be an address of up to " + MAX_LINK + " characters, without spaces");
        }
        final URI uri;
        try {
            uri = new URI(value);
        } catch (URISyntaxException invalid) {
            throw ApiException.badRequest("A link must be a valid address");
        }
        String scheme = uri.getScheme() == null ? "" : uri.getScheme().toLowerCase(Locale.ROOT);
        if (!scheme.equals("http") && !scheme.equals("https")) {
            throw ApiException.badRequest("A link must start with http:// or https://");
        }
        if (uri.getRawUserInfo() != null) {
            throw ApiException.badRequest("A link cannot carry a user name or a password");
        }
        String host = uri.getHost();
        if (host == null) {
            throw ApiException.badRequest("A link must have a site name");
        }
        String ascii;
        try {
            ascii = IDN.toASCII(host.toLowerCase(Locale.ROOT));
        } catch (IllegalArgumentException invalid) {
            throw ApiException.badRequest("A link must have a valid site name");
        }
        if (!HOST_CHARS.matcher(ascii).matches() || ascii.equals("localhost")) {
            throw ApiException.badRequest("A link must point to a public site");
        }
        String domain = ascii.startsWith("www.") ? ascii.substring(4) : ascii;
        return new Link(uri.toASCIIString(), domain);
    }

    /** Checks the number of each kind in one post; the links are the already-normalised ones. */
    public static void requireCounts(List<PostAttachment> attachments) {
        long images = attachments.stream().filter(a -> PostAttachment.IMAGE.equals(a.getKind())).count();
        long videos = attachments.stream().filter(a -> PostAttachment.VIDEO.equals(a.getKind())).count();
        long files = attachments.stream().filter(a -> PostAttachment.FILE.equals(a.getKind())).count();
        long links = attachments.stream().filter(a -> PostAttachment.LINK.equals(a.getKind())).count();
        if (attachments.size() > MAX_PER_POST) {
            throw ApiException.badRequest("A post has at most " + MAX_PER_POST + " attachments");
        }
        if (images > MAX_IMAGES || videos > MAX_VIDEOS || files > MAX_FILES || links > MAX_LINKS) {
            throw ApiException.badRequest("A post has at most " + MAX_IMAGES + " images, " + MAX_VIDEOS + " videos, "
                    + MAX_FILES + " files and " + MAX_LINKS + " links");
        }
    }
}
