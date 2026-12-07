-- Screenshot records (qits-3449): the outputs of one complete screenshot render, per
-- (repository, sources key, renderer image). A later run with the same sources and the same
-- renderer restores them instead of rendering again.
--
-- screenshot_record_content   one row per distinct canonical document (references and files, as
--                             JSON), stored gzip-compressed. Many records may share one.
-- screenshot_record           one row per (run, key): who recorded which content. A re-PUT by the
--                             same run replaces its row. The key must be derived from sources_tree
--                             and script_sha256, the writer's claim; everything else comes from the
--                             run's own row, never from the caller. Once a key holds content, other
--                             content for it is refused.
--                             release_branch scopes a record to one release request (its backing
--                             branch): qits-ci cannot compute a commit's tree, so it cannot tell
--                             whether two requests' sources match, and never serves across them.
--
-- A daily job deletes records past qits.ci.screenshot-records.retention-days and then content no
-- record uses. No foreign key to ci_run: a record outlives a pruned run.
create table screenshot_record_content (
    content_sha256 varchar(64) not null primary key,
    body bytea not null,
    reference_count integer not null,
    file_count integer not null,
    created_at timestamp(6) with time zone not null
);

create table screenshot_record (
    id uuid not null primary key,
    project_id varchar(255) not null,
    repo_name varchar(255) not null,
    record_key varchar(64) not null,
    renderer_image text not null,
    content_sha256 varchar(64) not null references screenshot_record_content (content_sha256),
    run_id varchar(255) not null,
    commit_sha varchar(64) not null,
    release_branch varchar(255) not null,
    sources_tree varchar(64) not null,
    script_sha256 varchar(64) not null,
    created_at timestamp(6) with time zone not null,
    constraint uq_screenshot_record_run_key unique (run_id, record_key)
);

create index idx_screenshot_record_lookup
    on screenshot_record (project_id, repo_name, record_key, renderer_image, release_branch);

create index idx_screenshot_record_created on screenshot_record (created_at);
