-- V2.15.0.20240126132805 (temporal/annual characterization) was merged upstream after later
-- 2.15.0 migrations had already been released, so a database that ran a 2.15 release has a
-- higher version recorded and Flyway (out-of-order: false, validate-on-migrate: false) silently
-- skips it. The entities then query fe_analysis.supports_annual / supports_temporal and
-- cc_analysis.id / include_annual / include_temporal, which do not exist, and every
-- characterization and feature analysis request fails. Everything here is idempotent, so it is a
-- no-op on installs from the B2.99.0006 baseline and on databases where the migration did run.
-- The 2.x permission row from that migration is not recreated: 3.x no longer uses it.

ALTER TABLE ${ohdsiSchema}.fe_analysis
    ADD COLUMN IF NOT EXISTS supports_annual BOOLEAN DEFAULT false,
    ADD COLUMN IF NOT EXISTS supports_temporal BOOLEAN DEFAULT false;

-- Same lists as V2.15.0.20240126132805, with the comma that was missing there after
-- 'MeasurementShortTerm' (it left that design and 'ObservationAnyTimePrior' unflagged).
UPDATE ${ohdsiSchema}.fe_analysis
    SET supports_annual = TRUE
WHERE design IN (
    'ConditionOccurrenceAnyTimePrior',
    'ConditionOccurrenceLongTerm',
    'ConditionOccurrenceMediumTerm',
    'ConditionOccurrenceShortTerm',
    'ConditionOccurrencePrimaryInpatientAnyTimePrior',
    'ConditionOccurrencePrimaryInpatientLongTerm',
    'ConditionOccurrencePrimaryInpatientMediumTerm',
    'ConditionOccurrencePrimaryInpatientShortTerm',
    'ConditionEraAnyTimePrior',
    'ConditionEraLongTerm',
    'ConditionEraMediumTerm',
    'ConditionEraShortTerm',
    'ConditionEraOverlapping',
    'ConditionEraStartLongTerm',
    'ConditionEraStartMediumTerm',
    'ConditionEraStartShortTerm',
    'DrugExposureAnyTimePrior',
    'DrugExposureLongTerm',
    'DrugExposureMediumTerm',
    'DrugExposureShortTerm',
    'DrugEraAnyTimePrior',
    'DrugEraLongTerm',
    'DrugEraMediumTerm',
    'DrugEraShortTerm',
    'DrugEraOverlapping',
    'DrugEraStartLongTerm',
    'DrugEraStartMediumTerm',
    'DrugEraStartShortTerm',
    'ProcedureOccurrenceAnyTimePrior',
    'ProcedureOccurrenceLongTerm',
    'ProcedureOccurrenceMediumTerm',
    'ProcedureOccurrenceShortTerm',
    'DeviceExposureAnyTimePrior',
    'DeviceExposureLongTerm',
    'DeviceExposureMediumTerm',
    'DeviceExposureShortTerm',
    'MeasurementAnyTimePrior',
    'MeasurementLongTerm',
    'MeasurementMediumTerm',
    'MeasurementShortTerm',
    'ObservationAnyTimePrior',
    'ObservationLongTerm',
    'ObservationMediumTerm',
    'ObservationShortTerm'
)
  AND supports_annual IS DISTINCT FROM TRUE;

UPDATE ${ohdsiSchema}.fe_analysis
    SET supports_temporal = TRUE
WHERE design IN (
    'DemographicsGender',
    'DemographicsAge',
    'DemographicsAgeGroup',
    'DemographicsRace',
    'DemographicsEthnicity',
    'DemographicsIndexYear',
    'DemographicsIndexMonth',
    'DemographicsPriorObservationTime',
    'DemographicsPostObservationTime',
    'DemographicsTimeInCohort',
    'DemographicsIndexYearMonth',
    'CareSiteId',
    'ConditionOccurrence',
    'ConditionOccurrencePrimaryInpatient',
    'ConditionEraStart',
    'ConditionEraOverlap',
    'ConditionEraGroupStart',
    'ConditionEraGroupOverlap',
    'DrugExposure',
    'DrugEraStart',
    'DrugEraOverlap',
    'DrugEraGroupStart',
    'DrugEraGroupOverlap',
    'ProcedureOccurrence',
    'DeviceExposure',
    'Measurement',
    'MeasurementValue',
    'MeasurementRangeGroup',
    'MeasurementValueAsConcept',
    'Observation',
    'ObservationValueAsConcept',
    'CharlsonIndex',
    'Dcsi',
    'Chads2',
    'Chads2Vasc',
    'Hfrs',
    'DistinctConditionCount',
    'DistinctIngredientCount',
    'DistinctProcedureCount',
    'DistinctMeasurementCount',
    'DistinctObservationCount',
    'VisitCount',
    'VisitConceptCount'
)
  AND supports_temporal IS DISTINCT FROM TRUE;

CREATE SEQUENCE IF NOT EXISTS ${ohdsiSchema}.cc_analysis_seq;

ALTER TABLE ${ohdsiSchema}.cc_analysis
    ADD COLUMN IF NOT EXISTS id BIGINT NOT NULL DEFAULT nextval('${ohdsiSchema}.cc_analysis_seq'),
    ADD COLUMN IF NOT EXISTS include_annual BOOLEAN DEFAULT false,
    ADD COLUMN IF NOT EXISTS include_temporal BOOLEAN DEFAULT false;

SELECT setval('${ohdsiSchema}.cc_analysis_seq', COALESCE(MAX(id) + 1, 1), false) FROM ${ohdsiSchema}.cc_analysis;

-- 2.x keyed cc_analysis on (cohort_characterization_id, fe_analysis_id); 3.x keys it on id.
DO $$
DECLARE
    pk_name text;
    pk_cols text[];
BEGIN
    SELECT c.conname, array_agg(a.attname::text ORDER BY a.attname)
      INTO pk_name, pk_cols
      FROM pg_constraint c
      JOIN pg_attribute a ON a.attrelid = c.conrelid AND a.attnum = ANY (c.conkey)
     WHERE c.conrelid = '${ohdsiSchema}.cc_analysis'::regclass
       AND c.contype = 'p'
     GROUP BY c.conname;

    IF pk_name IS NOT NULL AND pk_cols <> ARRAY['id'] THEN
        EXECUTE format('ALTER TABLE ${ohdsiSchema}.cc_analysis DROP CONSTRAINT %I', pk_name);
        pk_name := NULL;
    END IF;

    IF pk_name IS NULL THEN
        ALTER TABLE ${ohdsiSchema}.cc_analysis ADD CONSTRAINT cc_analysis_pkey PRIMARY KEY (id);
    END IF;
END $$;
