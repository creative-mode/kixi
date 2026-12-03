package ao.creativemode.kixi.notices;

import java.time.OffsetDateTime;
import java.util.List;

/** O contrato HTTP dos avisos da escola. */
public final class NoticeDtos {

    private NoticeDtos() {
    }

    /** Restrição opcional: {@code kind} é CLASS (turma), COURSE (curso) ou GRADE (classe/ano, ex. 12). */
    public record Target(String kind, Long refId) {
    }

    /** {@code institutionId} só conta ao criar; audience é TEACHERS, STUDENTS ou BOTH; priority NORMAL ou IMPORTANT. */
    public record NoticeRequest(
            Long institutionId,
            String title,
            String body,
            String audience,
            String priority,
            OffsetDateTime expiresAt,
            String linkUrl,
            String attachmentUrl,
            String attachmentName,
            List<Target> targets) {
    }

    /** O aviso visto por quem o gere: com a contagem de destinatários e de leitores. */
    public record ManagedNotice(
            Long id,
            Long institutionId,
            String title,
            String body,
            String audience,
            String priority,
            OffsetDateTime expiresAt,
            String linkUrl,
            String attachmentUrl,
            String attachmentName,
            List<Target> targets,
            OffsetDateTime createdAt,
            OffsetDateTime updatedAt,
            boolean expired,
            long recipients,
            long readers) {
    }

    /** O aviso visto por quem o recebe. */
    public record MyNotice(
            Long id,
            Long institutionId,
            String institutionName,
            String title,
            String body,
            String audience,
            String priority,
            OffsetDateTime expiresAt,
            String linkUrl,
            String attachmentUrl,
            String attachmentName,
            OffsetDateTime createdAt,
            boolean read) {
    }

    public record MyNotices(List<MyNotice> items, long unread) {
    }

    public record InstitutionRef(Long id, String name) {
    }

    public record ClassOption(Long id, String code, Integer grade, Long courseId, String courseName, String schoolYear) {
    }

    public record CourseOption(Long id, String name) {
    }

    public record Options(List<ClassOption> classes, List<CourseOption> courses, List<Integer> grades) {
    }
}
