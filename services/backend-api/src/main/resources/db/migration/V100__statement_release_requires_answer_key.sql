-- #690: a V69 libertava o enunciado no fecho/correção da sala sem validar gabarito/chave.
-- Um enunciado sem opção correta marcada em questões com opções não pode ficar visível para alunos.
CREATE OR REPLACE FUNCTION release_statement_if_graded(sid BIGINT) RETURNS VOID AS $$
BEGIN
    UPDATE statements s SET visible = TRUE, release_after_exam = FALSE, updated_at = CURRENT_TIMESTAMP
    WHERE s.id = sid AND s.release_after_exam
      AND NOT EXISTS (SELECT 1 FROM exam_rooms r WHERE r.statement_id = sid AND r.status <> 'CLOSED')
      AND NOT EXISTS (SELECT 1 FROM simulation_answers a JOIN simulations x ON x.id = a.simulation_id
                      WHERE x.statement_id = sid AND x.exam_room_id IS NOT NULL AND x.deleted_at IS NULL
                        AND a.deleted_at IS NULL AND a.review_status = 'PENDING_REVIEW')
      -- #690: gabarito/chave completo (mesma regra de StatementService.answerKeyComplete / AnalyticsSql.MISSING_KEY)
      AND NOT EXISTS (
          SELECT 1 FROM questions q
          WHERE q.statement_id = s.id AND q.deleted_at IS NULL
            AND EXISTS (
                SELECT 1 FROM question_options o
                WHERE o.question_id = q.id AND o.deleted_at IS NULL)
            AND NOT EXISTS (
                SELECT 1 FROM question_options o
                WHERE o.question_id = q.id AND o.deleted_at IS NULL AND o.is_correct = TRUE)
      );
END;
$$ LANGUAGE plpgsql;
