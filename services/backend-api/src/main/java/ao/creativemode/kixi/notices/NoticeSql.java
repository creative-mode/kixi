package ao.creativemode.kixi.notices;

/**
 * Quem pertence ao público de um aviso, escrito uma vez só: a lista de quem recebe, o «lido» e as contagens de quem
 * gere usam o mesmo critério, por isso um aluno nunca vê o que a contagem não lhe atribui.
 *
 * <p>Pertencer à escola é a ligação (institution_students / institution_teachers). Com restrição a turmas, cursos ou
 * classes, conta a matrícula ativa do aluno e a atribuição de ensino do professor numa turma dessa mesma escola.
 */
final class NoticeSql {

    private NoticeSql() {
    }

    private static final String TARGET_MATCH = """
            (t.kind = 'CLASS' AND t.ref_id = cl.id)
            OR (t.kind = 'COURSE' AND t.ref_id = cl.course_id)
            OR (t.kind = 'GRADE' AND t.ref_id = cl.grade)""";

    /** {@code ACC} é a expressão da conta; {@code n} é o aviso. */
    static final String STUDENT_MATCH = """
            (EXISTS (SELECT 1 FROM users u JOIN institution_students s ON s.user_id = u.id AND s.deleted_at IS NULL
                     WHERE u.account_id = ACC AND u.deleted_at IS NULL AND s.institution_id = n.institution_id)
             AND (NOT EXISTS (SELECT 1 FROM institution_notice_targets t WHERE t.notice_id = n.id)
                  OR EXISTS (SELECT 1 FROM enrollments e
                             JOIN classes cl ON cl.id = e.class_id AND cl.deleted_at IS NULL AND cl.institution_id = n.institution_id
                             JOIN institution_notice_targets t ON t.notice_id = n.id AND (%s)
                             WHERE e.account_id = ACC AND e.status = 'ACTIVE' AND e.deleted_at IS NULL)))
            """.formatted(TARGET_MATCH);

    static final String TEACHER_MATCH = """
            (EXISTS (SELECT 1 FROM teachers th JOIN institution_teachers it ON it.teacher_id = th.id AND it.deleted_at IS NULL
                     WHERE th.account_id = ACC AND th.deleted_at IS NULL AND it.institution_id = n.institution_id)
             AND (NOT EXISTS (SELECT 1 FROM institution_notice_targets t WHERE t.notice_id = n.id)
                  OR EXISTS (SELECT 1 FROM teachers th
                             JOIN teaching_assignments ta ON ta.teacher_id = th.id AND ta.deleted_at IS NULL
                             JOIN classes cl ON cl.id = ta.class_id AND cl.deleted_at IS NULL AND cl.institution_id = n.institution_id
                             JOIN institution_notice_targets t ON t.notice_id = n.id AND (%s)
                             WHERE th.account_id = ACC AND th.deleted_at IS NULL)))
            """.formatted(TARGET_MATCH);

    /** O aviso está à vista (não retirado, não expirado) e a conta ACC pertence ao seu público. */
    static String visibleTo(String acc) {
        return """
                n.withdrawn_at IS NULL AND (n.expires_at IS NULL OR n.expires_at > CURRENT_TIMESTAMP)
                AND ((n.audience IN ('TEACHERS', 'BOTH') AND %s) OR (n.audience IN ('STUDENTS', 'BOTH') AND %s))
                """.formatted(TEACHER_MATCH, STUDENT_MATCH).replace("ACC", acc);
    }

    /** Lido: abriu o aviso, ou marcou tudo como lido no sino depois de ele ter sido emitido. */
    static String readBy(String acc) {
        return """
                (EXISTS (SELECT 1 FROM institution_notice_reads r WHERE r.notice_id = n.id AND r.account_id = ACC)
                 OR EXISTS (SELECT 1 FROM notification_reads nr WHERE nr.account_id = ACC AND nr.read_at >= n.created_at))
                """.replace("ACC", acc);
    }

    /** Contas que compõem o público do aviso {@code n} (candidatas: quem está ligado à escola). */
    static final String RECIPIENTS = """
            SELECT a.id FROM accounts a
            WHERE a.deleted_at IS NULL
              AND a.id IN (SELECT u.account_id FROM users u JOIN institution_students s ON s.user_id = u.id AND s.deleted_at IS NULL
                           WHERE s.institution_id = n.institution_id
                           UNION
                           SELECT th.account_id FROM teachers th JOIN institution_teachers it ON it.teacher_id = th.id AND it.deleted_at IS NULL
                           WHERE it.institution_id = n.institution_id AND th.account_id IS NOT NULL)
              AND ((n.audience IN ('TEACHERS', 'BOTH') AND %s) OR (n.audience IN ('STUDENTS', 'BOTH') AND %s))
            """.formatted(TEACHER_MATCH, STUDENT_MATCH).replace("ACC", "a.id");
}
