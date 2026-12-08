-- The index behind a repository's run listing (qits-3468).
--
-- GET /ci/api/runs?repositoryId= answers the newest n builds of one repository, ordered
-- created_at desc, id desc. idx_ci_run_repo_id (V1) finds the repository's rows but not their order,
-- so every listing read and sorted the repository's whole history before taking its head. This
-- index answers the ordered head directly, and its leading column serves every read the old one did.
create index idx_ci_run_repo_listing on ci_run (repo_id, created_at desc, id desc);
