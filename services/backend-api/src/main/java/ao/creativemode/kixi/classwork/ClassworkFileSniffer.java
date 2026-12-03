package ao.creativemode.kixi.classwork;

import ao.creativemode.kixi.shared.exception.ApiException;
import ao.creativemode.kixi.shared.storage.UploadSniffer;
import java.nio.ByteBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import org.springframework.http.HttpStatus;

/**
 * O que um ficheiro de material realmente é: decide-se pelos primeiros bytes e a extensão tem de concordar. O nome e o
 * {@code Content-Type} que o cliente mandou nunca contam. Só entra o que está na lista: documentos, folhas, apresentações
 * (sem macros), PDF sem script, imagens, texto simples, áudio e vídeo comuns. Executáveis, scripts, HTML, SVG, arquivos
 * comprimidos e o formato antigo do Office (que carrega macros) ficam de fora.
 */
public final class ClassworkFileSniffer {

    public static final long MAX_BYTES = 15L * 1024 * 1024;
    private static final long MAX_PIXELS = 40_000_000L;
    private static final int MAX_PDF_PAGES = 600;

    public record Detected(String mimeType, String extension) {
    }

    private record Rule(String mime, java.util.Set<String> extensions) {
    }

    private static final Map<String, Rule> RULES = Map.ofEntries(
            Map.entry("pdf", new Rule("application/pdf", java.util.Set.of("pdf"))),
            Map.entry("jpeg", new Rule("image/jpeg", java.util.Set.of("jpg", "jpeg"))),
            Map.entry("png", new Rule("image/png", java.util.Set.of("png"))),
            Map.entry("webp", new Rule("image/webp", java.util.Set.of("webp"))),
            Map.entry("gif", new Rule("image/gif", java.util.Set.of("gif"))),
            Map.entry("docx", new Rule("application/vnd.openxmlformats-officedocument.wordprocessingml.document", java.util.Set.of("docx"))),
            Map.entry("xlsx", new Rule("application/vnd.openxmlformats-officedocument.spreadsheetml.sheet", java.util.Set.of("xlsx"))),
            Map.entry("pptx", new Rule("application/vnd.openxmlformats-officedocument.presentationml.presentation", java.util.Set.of("pptx"))),
            Map.entry("odt", new Rule("application/vnd.oasis.opendocument.text", java.util.Set.of("odt"))),
            Map.entry("ods", new Rule("application/vnd.oasis.opendocument.spreadsheet", java.util.Set.of("ods"))),
            Map.entry("odp", new Rule("application/vnd.oasis.opendocument.presentation", java.util.Set.of("odp"))),
            Map.entry("mp4", new Rule("video/mp4", java.util.Set.of("mp4", "m4v"))),
            Map.entry("mov", new Rule("video/quicktime", java.util.Set.of("mov"))),
            Map.entry("webm", new Rule("video/webm", java.util.Set.of("webm"))),
            Map.entry("mp3", new Rule("audio/mpeg", java.util.Set.of("mp3"))),
            Map.entry("text", new Rule("text/plain", java.util.Set.of("txt", "csv", "md"))));

    private ClassworkFileSniffer() {
    }

    /** O tipo do ficheiro, ou {@code 415} se não for um dos aceites ou se a extensão não corresponder ao conteúdo. */
    public static Detected detect(String fileName, byte[] bytes) {
        if (bytes == null || bytes.length == 0) {
            throw ApiException.badRequest("The file is empty");
        }
        if (bytes.length > MAX_BYTES) {
            throw ApiException.badRequest("A file can be at most 15 MB");
        }
        String extension = extensionOf(fileName);
        String kind = kindOf(bytes);
        if (kind == null && looksLikeText(bytes)) {
            kind = "text";
        }
        Rule rule = kind == null ? null : RULES.get(kind);
        if (rule == null || !rule.extensions().contains(extension)) {
            throw unsupported();
        }
        switch (kind) {
            case "pdf" -> UploadSniffer.requireSafe(UploadSniffer.Kind.PDF, bytes, MAX_PIXELS, MAX_PDF_PAGES);
            case "jpeg" -> UploadSniffer.requireSafe(UploadSniffer.Kind.JPEG, bytes, MAX_PIXELS, 1);
            case "png" -> UploadSniffer.requireSafe(UploadSniffer.Kind.PNG, bytes, MAX_PIXELS, 1);
            case "webp" -> UploadSniffer.requireSafe(UploadSniffer.Kind.WEBP, bytes, MAX_PIXELS, 1);
            default -> {
            }
        }
        return new Detected(rule.mime(), extension.equals("jpeg") ? "jpg" : extension);
    }

    private static String kindOf(byte[] b) {
        Optional<UploadSniffer.Kind> common = UploadSniffer.detect(b);
        if (common.isPresent()) {
            return common.get().name().toLowerCase(Locale.ROOT);
        }
        if (b.length < 12) {
            return null;
        }
        if (startsWith(b, "GIF87a") || startsWith(b, "GIF89a")) {
            return "gif";
        }
        if (b[0] == 'P' && b[1] == 'K' && b[2] == 3 && b[3] == 4) {
            return zipKind(b);
        }
        if (b[4] == 'f' && b[5] == 't' && b[6] == 'y' && b[7] == 'p') {
            String brand = new String(b, 8, 4, StandardCharsets.ISO_8859_1);
            return brand.equals("qt  ") ? "mov" : "mp4";
        }
        if ((b[0] & 0xFF) == 0x1A && (b[1] & 0xFF) == 0x45 && (b[2] & 0xFF) == 0xDF && (b[3] & 0xFF) == 0xA3) {
            return "webm";
        }
        if (startsWith(b, "ID3") || ((b[0] & 0xFF) == 0xFF && (b[1] & 0xE0) == 0xE0)) {
            return "mp3";
        }
        return null;
    }

    /** Office Open XML e OpenDocument são zips: o que os distingue está nos nomes das entradas, que não vêm comprimidos. */
    private static String zipKind(byte[] b) {
        String head = new String(b, 0, Math.min(b.length, 400), StandardCharsets.ISO_8859_1);
        if (head.contains("mimetype")) {
            if (head.contains("application/vnd.oasis.opendocument.text")) return "odt";
            if (head.contains("application/vnd.oasis.opendocument.spreadsheet")) return "ods";
            if (head.contains("application/vnd.oasis.opendocument.presentation")) return "odp";
            return null;
        }
        String all = new String(b, StandardCharsets.ISO_8859_1);
        if (!all.contains("[Content_Types].xml") || all.contains("vbaProject.bin")) {
            return null;
        }
        if (all.contains("word/document.xml")) return "docx";
        if (all.contains("xl/workbook.xml")) return "xlsx";
        if (all.contains("ppt/presentation.xml")) return "pptx";
        return null;
    }

    private static boolean looksLikeText(byte[] b) {
        for (byte value : b) {
            if (value == 0) {
                return false;
            }
        }
        try {
            StandardCharsets.UTF_8.newDecoder().onMalformedInput(CodingErrorAction.REPORT)
                    .onUnmappableCharacter(CodingErrorAction.REPORT).decode(ByteBuffer.wrap(b));
            return !startsWith(b, "#!") && !startsWith(b, "MZ");
        } catch (CharacterCodingException ex) {
            return false;
        }
    }

    private static boolean startsWith(byte[] b, String prefix) {
        if (b.length < prefix.length()) {
            return false;
        }
        for (int i = 0; i < prefix.length(); i++) {
            if (b[i] != (byte) prefix.charAt(i)) {
                return false;
            }
        }
        return true;
    }

    static String extensionOf(String fileName) {
        if (fileName == null) {
            return "";
        }
        int dot = fileName.lastIndexOf('.');
        return dot < 0 || dot == fileName.length() - 1 ? "" : fileName.substring(dot + 1).toLowerCase(Locale.ROOT);
    }

    /** O nome a mostrar: sem caminho, sem controlo, no máximo 120 caracteres. */
    static String safeName(String fileName) {
        String name = fileName == null ? "ficheiro" : fileName.replace('\\', '/');
        name = name.substring(name.lastIndexOf('/') + 1).replaceAll("[\\p{Cntrl}\"<>|:*?]", "").trim();
        if (name.isEmpty()) {
            name = "ficheiro";
        }
        if (name.length() > 120) {
            String ext = extensionOf(name);
            name = name.substring(0, 110) + (ext.isEmpty() ? "" : "." + ext);
        }
        return name;
    }

    private static ApiException unsupported() {
        return new ApiException(HttpStatus.UNSUPPORTED_MEDIA_TYPE, "Unsupported Media Type",
                "Send a PDF, Word/Excel/PowerPoint (docx, xlsx, pptx), OpenDocument, image, text, audio or video file.",
                "CLASSWORK_FILE_UNSUPPORTED");
    }
}
