package ao.creativemode.kixi.feed.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import ao.creativemode.kixi.feed.model.PostAttachment;
import ao.creativemode.kixi.shared.exception.ApiException;
import java.util.Collections;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

class AttachmentRulesTest {

    @Test
    void aNameLosesItsPathAndItsOwnExtensionAndGetsTheRealOne() {
        assertThat(AttachmentRules.sanitizeName("C:\\Users\\ana\\relatório final.pdf.exe", "pdf")).isEqualTo("relatório final.pdf");
        assertThat(AttachmentRules.sanitizeName("../../etc/passwd", "txt")).isEqualTo("passwd.txt");
        assertThat(AttachmentRules.sanitizeName("a.png", "png")).isEqualTo("a.png");
    }

    @Test
    void controlAndDirectionCharactersAreRemoved() {
        String tricky = "doc\u202Efdp.exe";
        String clean = AttachmentRules.sanitizeName(tricky, "pdf");
        assertThat(clean).doesNotContain("\u202E").endsWith(".pdf");
        assertThat(AttachmentRules.sanitizeName("a\r\nb\"; filename=\"x.exe", "zip")).doesNotContain("\r", "\n", "\"", ";");
    }

    @Test
    void anEmptyOrDotOnlyNameBecomesADefaultAndALongOneIsCut() {
        assertThat(AttachmentRules.sanitizeName("", "pdf")).isEqualTo("anexo.pdf");
        assertThat(AttachmentRules.sanitizeName(null, "zip")).isEqualTo("anexo.zip");
        assertThat(AttachmentRules.sanitizeName("...", "zip")).isEqualTo("anexo.zip");
        assertThat(AttachmentRules.sanitizeName("x".repeat(300), "docx").length()).isLessThanOrEqualTo(AttachmentRules.MAX_NAME);
    }

    @Test
    void aLinkIsKeptWithItsDomainWithoutWww() {
        var link = AttachmentRules.link("  https://www.Wikipedia.org/wiki/Angola?x=1#top ");
        assertThat(link.url()).isEqualTo("https://www.Wikipedia.org/wiki/Angola?x=1#top");
        assertThat(link.domain()).isEqualTo("wikipedia.org");
        assertThat(AttachmentRules.link("http://khanacademy.org").domain()).isEqualTo("khanacademy.org");
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "javascript:alert(1)", "data:text/html,<script>alert(1)</script>", "file:///etc/passwd", "ftp://a.com/x",
            "//evil.com", "/relative", "https://user:pass@a.com", "https://", "https://localhost/x", "https://nodots",
            "https://a b.com", "https://exa mple.com", "", "   ", "mailto:a@b.com", "https://-bad.com", "http://[::1]/"})
    void anythingThatIsNotAPublicHttpOrHttpsAddressIsRefused(String raw) {
        assertThatThrownBy(() -> AttachmentRules.link(raw)).isInstanceOf(ApiException.class);
    }

    @Test
    void aTooLongLinkIsRefused() {
        assertThatThrownBy(() -> AttachmentRules.link("https://a.com/" + "x".repeat(600))).isInstanceOf(ApiException.class);
    }

    @Test
    void theCountsOfEachKindAreLimited() {
        assertThat(count(PostAttachment.IMAGE, 10)).isNotNull();
        AttachmentRules.requireCounts(count(PostAttachment.IMAGE, 10));
        assertThatThrownBy(() -> AttachmentRules.requireCounts(count(PostAttachment.VIDEO, 3))).isInstanceOf(ApiException.class);
        assertThatThrownBy(() -> AttachmentRules.requireCounts(count(PostAttachment.FILE, 6))).isInstanceOf(ApiException.class);
        assertThatThrownBy(() -> AttachmentRules.requireCounts(count(PostAttachment.LINK, 6))).isInstanceOf(ApiException.class);
        List<PostAttachment> eleven = new java.util.ArrayList<>(count(PostAttachment.IMAGE, 6));
        eleven.addAll(count(PostAttachment.FILE, 5));
        assertThatThrownBy(() -> AttachmentRules.requireCounts(eleven)).isInstanceOf(ApiException.class);
    }

    @Test
    void theSizeLimitDependsOnTheKind() {
        assertThat(AttachmentRules.maxBytes(PostAttachment.IMAGE)).isEqualTo(10L << 20);
        assertThat(AttachmentRules.maxBytes(PostAttachment.VIDEO)).isEqualTo(20L << 20);
        assertThat(AttachmentRules.maxBytes(PostAttachment.FILE)).isEqualTo(15L << 20);
        assertThat(AttachmentRules.maxUploadBytes()).isEqualTo(20L << 20);
    }

    private static List<PostAttachment> count(String kind, int n) {
        return Collections.nCopies(n, PostAttachment.builder().kind(kind).build());
    }
}
