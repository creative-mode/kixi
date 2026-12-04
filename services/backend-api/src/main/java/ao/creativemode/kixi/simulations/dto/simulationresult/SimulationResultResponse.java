package ao.creativemode.kixi.simulations.dto.simulationresult;

import ao.creativemode.kixi.simulations.model.CorrectionStatus;
import ao.creativemode.kixi.simulations.model.SimulationStatus;
import java.time.LocalDateTime;
import java.util.List;
import com.fasterxml.jackson.annotation.JsonInclude;

/**
 * The outcome of a finished simulation, with the answer key.
 *
 * <p>This is the only route that shows a student which option was right, and the
 * only one that shows the model answer. Before a simulation reaches
 * {@link SimulationStatus#FINISHED} it does not exist: a result is something that
 * happened, not something you can read while it is still happening.
 *
 * <p>The shape is deliberately flat — every question carries its options — so a
 * client renders the corrected paper from one response instead of walking back to
 * {@code /statements/{id}/full} and joining by hand.
 */
@JsonInclude(JsonInclude.Include.NON_NULL)
public record SimulationResultResponse(
        Long simulationId,
        SimulationStatus status,
        Double finalScore,
        Integer correctAnswers,
        Integer totalQuestions,
        Integer pendingReviewCount,
        /** kixi#609: o estado da correção das abertas (PENDING, IN_PROGRESS, DONE, FAILED), o mesmo do histórico e do cartão do feed. */
        CorrectionStatus correctionStatus,
        /** kixi#609: quando a última aberta ficou corrigida; só com {@code DONE} e pelo menos uma aberta. */
        LocalDateTime correctedAt,
        Integer timeSpentSeconds,
        LocalDateTime finishedAt,
        /** A sala de prova de onde veio a entrega; nulo numa simulação livre (o aluno treina sozinho). Só uma prova de sala aguarda o professor, uma simulação é corrigida pela IA e o resultado é final. */
        Long examRoomId,
        List<QuestionResult> questions
) {

    /**
     * One question, the answer for it, and what the student did.
     *
     * @param selectedOptionId what the student chose, null if the answer was free
     *                         text or the question was never reached
     * @param answerText       what the student wrote, when the question was not
     *                         answered by choosing an option
     * @param correctOptionId  the answer key; null when the question has no
     *                         option marked correct, which the approval gate
     *                         permits for an open question
     */
    @JsonInclude(JsonInclude.Include.NON_NULL)
    public record QuestionResult(
            Long questionId,
            Integer number,
            String text,
            String questionType,
            Double maxScore,
            String modelAnswer,
            Long correctOptionId,
            Long selectedOptionId,
            String answerText,
            Float scoreObtained,
            Boolean isCorrect,
            ao.creativemode.kixi.simulations.model.SimulationAnswerStatus reviewStatus,
            List<OptionResult> options,
            /** The group this question is an item of (an alínea); null for a top-level question. */
            Long parentId,
            /** The item's label inside its group (a, b, c...). Show "{parent number}{label}", never {@code number}. */
            String label,
            /** The common statement of the group, shown above the item. */
            String parentText,
            /** What the AI said about an open answer it corrected in the SchoolOps flow (kixi#542); null otherwise. */
            String aiFeedback,
            String aiLevel
    ) {
        public QuestionResult(Long questionId, Integer number, String text, String questionType, Double maxScore,
                String modelAnswer, Long correctOptionId, Long selectedOptionId, String answerText, Float scoreObtained,
                Boolean isCorrect, ao.creativemode.kixi.simulations.model.SimulationAnswerStatus reviewStatus,
                List<OptionResult> options, Long parentId, String label, String parentText) {
            this(questionId, number, text, questionType, maxScore, modelAnswer, correctOptionId, selectedOptionId, answerText,
                    scoreObtained, isCorrect, reviewStatus, options, parentId, label, parentText, null, null);
        }
    }

    @JsonInclude(JsonInclude.Include.NON_NULL)
    public record OptionResult(
            Long id,
            String optionLabel,
            String optionText,
            Boolean isCorrect
    ) { }
}
