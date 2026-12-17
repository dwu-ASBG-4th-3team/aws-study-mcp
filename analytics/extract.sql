-- Scope qa_export to exactly one completed full export before running.
-- Keep non-QA rows for user discovery only.
SELECT SUBSTR(item.pk.s, 6) AS user_id,
       item.sk.s AS sk, item.qaid.s AS qa_id,
       item.question.s AS question,
       COALESCE(NULLIF(TRIM(item.domain.s), ''), 'UNCLASSIFIED') AS domain,
       NULLIF(TRIM(REGEXP_REPLACE(LOWER(item.primarytag.s), '\s+', ' ')), '') AS primary_tag,
       NULLIF(TRIM(item.latestfeedback.s), '') AS latest_feedback,
       item.source.s AS source, item.createdat.s AS created_at,
       item.sessionid.s AS session_id,
       CASE WHEN item.sk.s LIKE 'QA#%' THEN true ELSE false END AS is_active_qa
FROM clfqa_dev_analytics.qa_export
WHERE item.pk.s LIKE 'USER#%'
ORDER BY user_id, sk;
