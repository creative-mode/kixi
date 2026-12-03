package ao.creativemode.kixi.notices;

import ao.creativemode.kixi.shared.exception.ApiException;
import java.net.URI;
import java.util.regex.Pattern;

/**
 * O que um aviso aceita como texto: simples, com quebras de linha, sem HTML, e ligações só http/https. O cliente mostra
 * o texto tal como vem (nunca como HTML), mas recusar marcação na origem evita que um dia alguém a interprete.
 */
final class NoticeText {

    static final int TITLE_MAX = 120;
    static final int BODY_MAX = 1000;
    static final int LINK_MAX = 500;
    static final int FILE_NAME_MAX = 120;

    private static final Pattern MARKUP = Pattern.compile("<\\s*[/!?a-zA-Z]");
    /** Caracteres de controlo (menos \n) e os que invertem ou escondem texto. */
    private static final Pattern CONTROL = Pattern.compile("[\\p{Cntrl}&&[^\\n]]|[\\u200B-\\u200F\\u202A-\\u202E\\u2066-\\u2069\\uFEFF]");
    /** O que o serviço de uploads devolve para uma imagem «post»: referência do armazenamento ou URL com a mesma chave. */
    private static final Pattern UPLOADED_IMAGE = Pattern.compile(
            "^(storage://|https?://[^\\s?#]+/)images/post/[0-9a-fA-F-]{36}\\.(jpg|png|webp)$");

    private NoticeText() {
    }

    static String plain(String value, String field, int max, boolean required) {
        String text = value == null ? "" : value.replace("\r\n", "\n").replace('\r', '\n');
        text = CONTROL.matcher(text).replaceAll("").trim();
        if (text.isEmpty()) {
            if (required) {
                throw ApiException.badRequest("O campo «" + field + "» é obrigatório");
            }
            return null;
        }
        if (text.length() > max) {
            throw ApiException.badRequest("O campo «" + field + "» não pode passar de " + max + " caracteres");
        }
        if (MARKUP.matcher(text).find()) {
            throw ApiException.badRequest("O campo «" + field + "» é texto simples: não pode conter HTML");
        }
        return text;
    }

    static String link(String value) {
        if (value == null || value.isBlank()) {
            return null;
        }
        String text = value.trim();
        if (text.length() > LINK_MAX) {
            throw ApiException.badRequest("A ligação não pode passar de " + LINK_MAX + " caracteres");
        }
        try {
            URI uri = new URI(text);
            String scheme = uri.getScheme();
            boolean ok = scheme != null && (scheme.equalsIgnoreCase("http") || scheme.equalsIgnoreCase("https"))
                    && uri.getHost() != null && uri.getUserInfo() == null && text.chars().noneMatch(Character::isWhitespace);
            if (!ok) {
                throw ApiException.badRequest("A ligação tem de ser um endereço http ou https");
            }
        } catch (java.net.URISyntaxException invalid) {
            throw ApiException.badRequest("A ligação tem de ser um endereço http ou https");
        }
        return text;
    }

    /** O anexo é sempre um ficheiro enviado pelo serviço de uploads (validado pelo conteúdo real), nunca um endereço livre. */
    static String attachment(String value) {
        if (value == null || value.isBlank()) {
            return null;
        }
        String text = value.trim();
        if (text.length() > LINK_MAX || !UPLOADED_IMAGE.matcher(text).matches()) {
            throw ApiException.badRequest("O anexo tem de ser uma imagem enviada pela plataforma");
        }
        return text;
    }
}
