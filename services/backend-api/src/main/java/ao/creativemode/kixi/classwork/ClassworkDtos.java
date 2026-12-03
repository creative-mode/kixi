package ao.creativemode.kixi.classwork;

import java.math.BigDecimal;
import java.util.List;

/** O contrato JSON dos materiais e das avaliações das turmas (professor e aluno). */
public final class ClassworkDtos {

    private ClassworkDtos() {
    }

    /** O que um professor (ou o administrador) pode trabalhar: uma turma + disciplina do ano letivo. */
    public record AssignmentView(Long id, Long classId, String className, String courseName, Long subjectId, String subjectName,
            Long schoolYearId, long studentCount, boolean canWrite) {
    }

    public record StudentView(Long accountId, String name) {
    }

    public record LinkItem(String url, String label) {
    }

    public record FileView(Long id, String name, String mimeType, long size) {
    }

    public record MaterialRequest(Long assignmentId, String title, String note, String audience, List<Long> studentIds,
            List<LinkItem> links, List<Long> fileIds) {
    }

    public record MaterialView(Long id, Long assignmentId, Long classId, String className, Long subjectId, String subjectName,
            String audience, String title, String note, List<LinkItem> links, List<FileView> files, List<StudentView> recipients,
            String authorName, String createdAt, String updatedAt) {
    }

    public record GradeEntry(Long accountId, BigDecimal score, String comment) {
    }

    public record AssessmentRequest(Long assignmentId, String title, String kind, BigDecimal maxScore, BigDecimal weight,
            String comment, String audience, BigDecimal sameScore, List<GradeEntry> grades, List<Long> removeAccountIds) {
    }

    public record GradeView(Long accountId, String name, BigDecimal score, String comment, String gradedBy, String updatedAt) {
    }

    public record AssessmentView(Long id, Long assignmentId, Long classId, String className, Long subjectId, String subjectName,
            String audience, String title, String kind, BigDecimal maxScore, BigDecimal weight, String comment, long gradedCount,
            long studentCount, BigDecimal averagePercent, List<GradeView> grades, String createdByName, String createdAt,
            String updatedAt) {
    }

    /** O que o aluno vê de um material: sem a lista de destinatários, que é dos outros alunos. */
    public record StudentMaterial(Long id, Long classId, Long subjectId, String subjectName, String title, String note,
            List<LinkItem> links, List<FileView> files, String authorName, String createdAt, String updatedAt) {
    }

    /** A nota do próprio aluno, com a cotação em que foi dada. */
    public record StudentGrade(Long id, Long subjectId, String subjectName, String title, String kind, BigDecimal score,
            BigDecimal maxScore, BigDecimal weight, BigDecimal percent, String comment, String assessmentComment, String teacherName,
            String gradedAt) {
    }
}
