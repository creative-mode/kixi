-- V99: remove as notas das turmas (class_assessments / class_assessment_grades), criadas na V97.
-- Eram redundantes com a cadeia oficial (plano do trimestre P1/P2/MAC -> sessões de correção do SchoolOps -> pauta)
-- e nunca alimentaram a pauta. Os materiais (class_materials, class_material_*) mantêm-se.
DROP TABLE IF EXISTS class_assessment_grades CASCADE;
DROP TABLE IF EXISTS class_assessments CASCADE;
