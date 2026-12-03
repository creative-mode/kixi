package ao.creativemode.kixi.classwork;

import java.util.List;

/** O contrato JSON dos materiais das turmas (professor e aluno). */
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

    /** O que o aluno vê de um material: sem a lista de destinatários, que é dos outros alunos. */
    public record StudentMaterial(Long id, Long classId, Long subjectId, String subjectName, String title, String note,
            List<LinkItem> links, List<FileView> files, String authorName, String createdAt, String updatedAt) {
    }
}
