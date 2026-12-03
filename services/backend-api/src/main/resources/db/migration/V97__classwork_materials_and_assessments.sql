-- V97: materiais e avaliações das turmas (professor -> alunos).
--
-- Tudo nasce de uma atribuição (teaching_assignments): é ela que diz que professor leciona que disciplina a que turma.
-- class_id/subject_id/school_year_id são copiados da atribuição no momento da criação, para a leitura do aluno não
-- depender de a atribuição continuar ativa. Registo próprio, separado das pautas (register_*): as pautas são
-- reescritas por inteiro pelo motor SchoolOps e uma nota «dada pelo professor» não podia ser apagada por esse replace.

CREATE TABLE class_materials (
    id            BIGSERIAL PRIMARY KEY,
    assignment_id BIGINT       NOT NULL REFERENCES teaching_assignments(id),
    class_id      BIGINT       NOT NULL REFERENCES classes(id),
    subject_id    BIGINT       NOT NULL REFERENCES subjects(id),
    school_year_id BIGINT      NOT NULL REFERENCES school_years(id),
    audience      VARCHAR(10)  NOT NULL,
    title         VARCHAR(160) NOT NULL,
    note          VARCHAR(1000),
    links         JSONB        NOT NULL DEFAULT '[]'::jsonb,
    created_by    BIGINT       NOT NULL REFERENCES accounts(id),
    updated_by    BIGINT       REFERENCES accounts(id),
    created_at    TIMESTAMP WITH TIME ZONE NOT NULL DEFAULT CURRENT_TIMESTAMP,
    updated_at    TIMESTAMP WITH TIME ZONE NOT NULL DEFAULT CURRENT_TIMESTAMP,
    deleted_at    TIMESTAMP WITH TIME ZONE,
    CONSTRAINT chk_class_materials_audience CHECK (audience IN ('CLASS', 'STUDENTS'))
);
CREATE INDEX idx_class_materials_class ON class_materials(class_id) WHERE deleted_at IS NULL;
CREATE INDEX idx_class_materials_assignment ON class_materials(assignment_id) WHERE deleted_at IS NULL;

-- Destinatários de um material com audience = STUDENTS.
CREATE TABLE class_material_recipients (
    material_id BIGINT NOT NULL REFERENCES class_materials(id) ON DELETE CASCADE,
    account_id  BIGINT NOT NULL REFERENCES accounts(id),
    PRIMARY KEY (material_id, account_id)
);
CREATE INDEX idx_class_material_recipients_account ON class_material_recipients(account_id);

-- Ficheiros: sobem primeiro (material_id nulo, só o autor os vê) e ligam-se ao material ao publicá-lo.
CREATE TABLE class_material_files (
    id          BIGSERIAL PRIMARY KEY,
    material_id BIGINT       REFERENCES class_materials(id) ON DELETE CASCADE,
    uploaded_by BIGINT       NOT NULL REFERENCES accounts(id),
    storage_key VARCHAR(300) NOT NULL,
    file_name   VARCHAR(200) NOT NULL,
    mime_type   VARCHAR(100) NOT NULL,
    size_bytes  BIGINT       NOT NULL,
    created_at  TIMESTAMP WITH TIME ZONE NOT NULL DEFAULT CURRENT_TIMESTAMP,
    CONSTRAINT chk_class_material_files_size CHECK (size_bytes > 0)
);
CREATE INDEX idx_class_material_files_material ON class_material_files(material_id);
CREATE INDEX idx_class_material_files_orphans ON class_material_files(created_at) WHERE material_id IS NULL;

CREATE TABLE class_assessments (
    id            BIGSERIAL PRIMARY KEY,
    assignment_id BIGINT       NOT NULL REFERENCES teaching_assignments(id),
    class_id      BIGINT       NOT NULL REFERENCES classes(id),
    subject_id    BIGINT       NOT NULL REFERENCES subjects(id),
    school_year_id BIGINT      NOT NULL REFERENCES school_years(id),
    audience      VARCHAR(10)  NOT NULL,
    title         VARCHAR(160) NOT NULL,
    kind          VARCHAR(20)  NOT NULL,
    max_score     NUMERIC(7,2) NOT NULL,
    weight        NUMERIC(5,2),
    comment       VARCHAR(500),
    created_by    BIGINT       NOT NULL REFERENCES accounts(id),
    updated_by    BIGINT       REFERENCES accounts(id),
    created_at    TIMESTAMP WITH TIME ZONE NOT NULL DEFAULT CURRENT_TIMESTAMP,
    updated_at    TIMESTAMP WITH TIME ZONE NOT NULL DEFAULT CURRENT_TIMESTAMP,
    deleted_at    TIMESTAMP WITH TIME ZONE,
    CONSTRAINT chk_class_assessments_audience CHECK (audience IN ('CLASS', 'STUDENTS')),
    CONSTRAINT chk_class_assessments_kind CHECK (kind IN ('TESTE', 'TRABALHO', 'PARTICIPACAO', 'OUTRO')),
    CONSTRAINT chk_class_assessments_max CHECK (max_score > 0),
    CONSTRAINT chk_class_assessments_weight CHECK (weight IS NULL OR (weight > 0 AND weight <= 100))
);
CREATE INDEX idx_class_assessments_class ON class_assessments(class_id) WHERE deleted_at IS NULL;
CREATE INDEX idx_class_assessments_assignment ON class_assessments(assignment_id) WHERE deleted_at IS NULL;

-- Uma nota por aluno e avaliação. graded_by/updated_by/updated_at são a auditoria mínima: quem lançou e quem alterou.
CREATE TABLE class_assessment_grades (
    assessment_id BIGINT       NOT NULL REFERENCES class_assessments(id) ON DELETE CASCADE,
    account_id    BIGINT       NOT NULL REFERENCES accounts(id),
    score         NUMERIC(7,2) NOT NULL,
    comment       VARCHAR(500),
    graded_by     BIGINT       NOT NULL REFERENCES accounts(id),
    updated_by    BIGINT       NOT NULL REFERENCES accounts(id),
    created_at    TIMESTAMP WITH TIME ZONE NOT NULL DEFAULT CURRENT_TIMESTAMP,
    updated_at    TIMESTAMP WITH TIME ZONE NOT NULL DEFAULT CURRENT_TIMESTAMP,
    PRIMARY KEY (assessment_id, account_id),
    CONSTRAINT chk_class_assessment_grades_score CHECK (score >= 0)
);
CREATE INDEX idx_class_assessment_grades_account ON class_assessment_grades(account_id);
