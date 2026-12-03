package ao.creativemode.kixi.notices;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import ao.creativemode.kixi.notices.NoticeDtos.NoticeRequest;
import ao.creativemode.kixi.shared.exception.ApiException;
import java.time.OffsetDateTime;
import java.util.List;
import org.junit.jupiter.api.Test;

/** O que um aviso aceita como texto, ligação e anexo, sem base de dados. */
class NoticeTextTest {

    private static NoticeRequest request(String title, String body, String audience, String link, String attachment) {
        return new NoticeRequest(1L, title, body, audience, null, null, link, attachment, "cartaz.png", List.of());
    }

    @Test
    void plainTextKeepsLineBreaksAndDropsControlCharacters() {
        assertThat(NoticeText.plain("  Linha 1\r\nLinha 2\u0007  ", "Texto", 100, true)).isEqualTo("Linha 1\nLinha 2");
    }

    @Test
    void markupIsRefused() {
        assertThatThrownBy(() -> NoticeText.plain("Olá <script>alert(1)</script>", "Texto", 100, true)).isInstanceOf(ApiException.class);
        assertThatThrownBy(() -> NoticeText.plain("<img src=x onerror=1>", "Texto", 100, true)).isInstanceOf(ApiException.class);
        // um sinal de menor numa conta não é marcação
        assertThat(NoticeText.plain("Nota < 10 e > 5", "Texto", 100, true)).isEqualTo("Nota < 10 e > 5");
    }

    @Test
    void limitsAndRequiredFields() {
        assertThatThrownBy(() -> NoticeText.plain("   ", "Título", 120, true)).isInstanceOf(ApiException.class);
        assertThatThrownBy(() -> NoticeText.plain("x".repeat(121), "Título", 120, true)).isInstanceOf(ApiException.class);
        assertThat(NoticeText.plain("   ", "Nome", 120, false)).isNull();
    }

    @Test
    void onlyHttpAndHttpsLinksPass() {
        assertThat(NoticeText.link("https://escola.ao/calendario")).isEqualTo("https://escola.ao/calendario");
        assertThat(NoticeText.link(" ")).isNull();
        for (String bad : List.of("javascript:alert(1)", "data:text/html;base64,AAAA", "ftp://x.ao/a", "//evil.ao", "https://user:pw@x.ao",
                "https://x.ao/a b", "mailto:a@b.ao", "https:///sem-host")) {
            assertThatThrownBy(() -> NoticeText.link(bad)).as(bad).isInstanceOf(ApiException.class);
        }
    }

    @Test
    void anAttachmentMustBeAPlatformUpload() {
        String id = "0b0e8a52-6d3a-4a6e-9a77-2f1b2c3d4e5f";
        assertThat(NoticeText.attachment("storage://images/post/" + id + ".png")).isNotNull();
        assertThat(NoticeText.attachment("https://api.kixi.ao/uploads/images/post/" + id + ".webp")).isNotNull();
        assertThat(NoticeText.attachment(null)).isNull();
        for (String bad : List.of("https://evil.ao/x.png", "storage://images/avatar/" + id + ".png", "storage://images/post/../../x.png",
                "https://api.kixi.ao/uploads/images/post/" + id + ".html")) {
            assertThatThrownBy(() -> NoticeText.attachment(bad)).as(bad).isInstanceOf(ApiException.class);
        }
    }

    @Test
    void validationNormalisesAudiencePriorityAndTargets() {
        var ok = NoticeService.validate(new NoticeRequest(1L, "Reunião", "Sexta às 10h", "both", "important", OffsetDateTime.now().plusDays(1),
                null, null, null, List.of(new NoticeDtos.Target("grade", 12L), new NoticeDtos.Target("GRADE", 12L))));
        assertThat(ok.audience()).isEqualTo("BOTH");
        assertThat(ok.priority()).isEqualTo("IMPORTANT");
        assertThat(ok.targets()).hasSize(1);
    }

    @Test
    void validationRefusesBadAudienceExpiryAndTargets() {
        assertThatThrownBy(() -> NoticeService.validate(request("T", "B", "EVERYONE", null, null))).isInstanceOf(ApiException.class);
        assertThatThrownBy(() -> NoticeService.validate(new NoticeRequest(1L, "T", "B", "BOTH", null, OffsetDateTime.now().minusMinutes(1),
                null, null, null, null))).isInstanceOf(ApiException.class);
        assertThatThrownBy(() -> NoticeService.validate(new NoticeRequest(1L, "T", "B", "BOTH", "URGENT", null, null, null, null, null)))
                .isInstanceOf(ApiException.class);
        assertThatThrownBy(() -> NoticeService.validate(new NoticeRequest(1L, "T", "B", "BOTH", null, null, null, null, null,
                List.of(new NoticeDtos.Target("SCHOOL", 1L))))).isInstanceOf(ApiException.class);
        assertThatThrownBy(() -> NoticeService.validate(request("Duas\nlinhas", "B", "BOTH", null, null))).isInstanceOf(ApiException.class);
    }

    @Test
    void targetsParse() {
        assertThat(NoticeService.parseTargets("CLASS:5,GRADE:12")).containsExactly(new NoticeDtos.Target("CLASS", 5L), new NoticeDtos.Target("GRADE", 12L));
        assertThat(NoticeService.parseTargets(null)).isEmpty();
    }
}
