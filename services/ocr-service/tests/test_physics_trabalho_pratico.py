"""Regression for the physics "trabalho prático" of #665: running footer inside the stem and numeric sub-parts.

The blocks are synthetic (one block per printed line) but follow the paper reported in the issue: two pages, a
"Ficha de Avaliação — Física — página N" footer on each one, and question 4 and 5 split as "4.1.", "4.2.", "4.3.".
"""

from app.ocr.postprocessing import OCRPostprocessor, TextBlock

HEADER = [
    "REPÚBLICA DE ANGOLA",
    "MINISTÉRIO DA EDUCAÇÃO",
    "ESCOLA PORTUGUESA DE LUANDA",
    "TRABALHO PRÁTICO – FÍSICA",
    "12ª CLASSE 1ª FASE Duração: 60 min",
]

PAGE_1 = HEADER + [
    "1. Num lançamento horizontal de um projétil, desprezando a resistência do ar, a componente horizontal da velocidade: (3 val.)",
    "A) aumenta uniformemente.",
    "B) mantém-se constante.",
    "C) diminui uniformemente.",
    "D) é nula.",
    "2. Um corpo descreve um movimento circular uniforme, numa trajetória de raio 0,50 m e com período 2,0 s. O módulo da velocidade do corpo é, aproximadamente: (3 val.)",
    "A) 0,25 m/s",
    "B) 0,79 m/s",
    "C) 1,6 m/s",
    "D) 3,1 m/s",
    "3. Classifique cada afirmação como verdadeira (V) ou falsa (F).",
    "a) Num movimento circular uniforme, a aceleração do corpo é nula. ( )",
    "b) Num movimento circular uniforme, o vetor aceleração é perpendicular ao vetor velocidade e aponta para o centro da trajetória. ( )",
    "c) Numa colisão num sistema isolado, o momento linear total do sistema conserva-se. ( )",
    "d) Numa colisão elástica, a energia cinética total do sistema diminui. ( )",
    "4. Uma bola é lançada horizontalmente, com velocidade de módulo 3,0 m s-1, do tampo de uma mesa que se encontra a 0,80 m do solo. Considere g = 10 m s-2 e despreze a resistência do ar.",
    "4.1. (1,5 val.) Determine o tempo de queda da bola.",
    "4.2. (1,5 val.) Determine o alcance da bola.",
    "4.3. (2 val.) Determine o módulo da velocidade da bola ao atingir o solo.",
]

PAGE_2 = [
    "5. Um carrinho A, de massa 2,0 kg, move-se com velocidade de módulo 3,0 m s-1 e colide com um carrinho B, de massa 1,0 kg, inicialmente em repouso.",
    "5.1. (1,5 val.) Determine o módulo da velocidade do conjunto após a colisão.",
    "5.2. (2 val.) Calcule a energia cinética dissipada.",
]


def _page(index, lines, footer):
    blocks, y = [], 120
    for text in lines:
        blocks.append(TextBlock(text=text, confidence=0.97, bbox=(100, y, 900, y + 28), page_index=index, line_index=len(blocks)))
        y += 44
    blocks.append(TextBlock(text=footer, confidence=0.95, bbox=(250, 1330, 750, 1358), page_index=index, line_index=len(blocks)))
    return blocks


def _extract():
    blocks = _page(0, PAGE_1, "Ficha de Avaliação — Física — página 1") + _page(1, PAGE_2, "Ficha de Avaliação — Física — página 2")
    _, questions, _, unmapped, _ = OCRPostprocessor().process(
        blocks, page_count=2, page_dimensions={0: (1000, 1400), 1: (1000, 1400)}
    )
    return {q.number: q for q in questions}, unmapped


def test_running_footer_does_not_stick_to_the_last_question_of_each_page():
    questions, unmapped = _extract()
    assert sorted(questions) == ["1", "2", "3", "4", "5"]
    for number in ("4", "5"):
        question = questions[number]
        text = " ".join([question.text, *(item.text for item in question.subitems_content)])
        assert "Ficha de Avaliação" not in text, number
        assert "página" not in text, number
    assert {block.text for block in unmapped} >= {
        "Ficha de Avaliação — Física — página 1",
        "Ficha de Avaliação — Física — página 2",
    }


def test_numeric_sub_parts_become_lettered_items_with_their_own_scores():
    questions, _ = _extract()
    four = questions["4"]
    assert [(item.label, item.cotacao) for item in four.subitems_content] == [("a", 1.5), ("b", 1.5), ("c", 2.0)]
    assert "4.1" not in four.text and "val." not in four.text
    assert four.subitems_content[1].text == "Determine o alcance da bola."
    five = questions["5"]
    assert [(item.label, item.cotacao) for item in five.subitems_content] == [("a", 1.5), ("b", 2.0)]


def test_a_measurement_that_looks_like_a_sub_part_stays_in_the_statement():
    lines = [
        "4. Uma bola é lançada de uma mesa. Considere:",
        "4.1. (1,5 val.) Determine o tempo de queda da bola.",
        "4.2. (1,5 val.) Determine o alcance da bola.",
        "4.3 m de altura inicial não é uma alínea, é a altura da mesa.",
    ]
    blocks = _page(0, HEADER + lines, "Ficha de Avaliação — Física — página 1") + _page(1, PAGE_2, "Ficha de Avaliação — Física — página 2")
    _, questions, _, _, _ = OCRPostprocessor().process(blocks, page_count=2, page_dimensions={0: (1000, 1400), 1: (1000, 1400)})
    four = next(q for q in questions if q.number == "4")
    assert [item.label for item in four.subitems_content] == ["a", "b"]
    assert "4.3 m de altura" in four.subitems_content[-1].text


def test_inline_score_with_the_val_abbreviation_is_read_and_removed_from_the_statement():
    questions, _ = _extract()
    assert questions["1"].cotacao == 3.0
    assert "val." not in questions["1"].text
    assert questions["2"].cotacao == 3.0


def test_sub_item_scores_that_do_not_add_up_to_the_question_raise_a_warning():
    lines = [
        "4. (5 val.) Uma bola é lançada horizontalmente de uma mesa com 0,80 m de altura.",
        "4.1. (1,5 val.) Determine o tempo de queda da bola.",
        "4.2. (1,4 val.) Determine o alcance da bola.",
        "4.3. (2 val.) Determine o módulo da velocidade da bola ao atingir o solo.",
    ]
    blocks = _page(0, HEADER + lines, "Ficha de Avaliação — Física — página 1") + _page(1, PAGE_2, "Ficha de Avaliação — Física — página 2")
    _, questions, _, _, warnings = OCRPostprocessor().process(blocks, page_count=2, page_dimensions={0: (1000, 1400), 1: (1000, 1400)})
    four = next(q for q in questions if q.number == "4")
    assert four.cotacao == 5.0
    mismatch = [w for w in warnings if w.code == "SUBITEM_SCORE_SUM"]
    assert [w.field for w in mismatch] == ["question_4"]
    assert "4,9" not in mismatch[0].message and "4.9" in mismatch[0].message
