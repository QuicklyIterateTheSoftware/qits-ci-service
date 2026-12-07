package eu.wohlben.qits.ci.control;

import com.fasterxml.jackson.core.JsonFactory;
import com.fasterxml.jackson.core.JsonGenerator;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import eu.wohlben.qits.ci.dto.CiScreenshotRecordDto;
import eu.wohlben.qits.ci.dto.CiScreenshotRecordStoredDto;
import eu.wohlben.qits.ci.dto.CiScreenshotRecordSubmission;
import eu.wohlben.qits.ci.dto.CiScreenshotRecordSubmission.File;
import eu.wohlben.qits.ci.dto.CiScreenshotRecordSubmission.Reference;
import eu.wohlben.qits.ci.entity.CiRun;
import eu.wohlben.qits.ci.entity.CiScreenshotRecord;
import eu.wohlben.qits.ci.entity.CiScreenshotRecordContent;
import eu.wohlben.qits.ci.entity.StepImages;
import eu.wohlben.qits.ci.error.BadRequestException;
import eu.wohlben.qits.ci.error.ConflictException;
import eu.wohlben.qits.ci.error.NotFoundException;
import eu.wohlben.qits.ci.persistence.CiRunRepository;
import eu.wohlben.qits.ci.persistence.CiScreenshotRecordContentRepository;
import eu.wohlben.qits.ci.persistence.CiScreenshotRecordRepository;
import eu.wohlben.qits.id.Ids;
import io.quarkus.narayana.jta.QuarkusTransaction;
import io.quarkus.scheduler.Scheduled;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import jakarta.transaction.Transactional;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Base64;
import java.util.Comparator;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.regex.Pattern;
import java.util.zip.GZIPInputStream;
import java.util.zip.GZIPOutputStream;
import org.eclipse.microprofile.config.inject.ConfigProperty;
import org.jboss.logging.Logger;

/**
 * Screenshot records (qits-3449): per (repository, release request, sources key, renderer image),
 * the outputs of one complete screenshot render, so a later run of the same request with the same
 * sources can skip the render.
 *
 * <p>The API's checks (key, run binding, status) are {@code CiScreenshotRecordController}'s. This
 * class holds what follows: who may write and read, the renderer image a run used, the body's rules,
 * the canonical document, storage, the sources check and retention.
 */
@ApplicationScoped
public class CiScreenshotRecords {

  private static final Logger LOG = Logger.getLogger(CiScreenshotRecords.class);

  /** A key, a sha256: 64 lowercase hex. */
  public static final Pattern HEX64 = Pattern.compile("[0-9a-f]{64}");

  /** A renderer image pinned by digest. */
  static final Pattern DIGEST_PIN = Pattern.compile(".+@sha256:[0-9a-f]{64}");

  /** The only automation kind that may write records. */
  public static final String SCREENSHOT_BASELINES_KIND = "screenshot-baselines";

  public static final int MAX_REFERENCES = 200_000;

  public static final int MAX_FILES = 10;

  /** The largest decoded file a record holds: 4 MiB. */
  public static final int MAX_FILE_BYTES = 4 * 1024 * 1024;

  /** A git tree id: sha-1 or sha-256, lowercase. */
  static final Pattern TREE = Pattern.compile("[0-9a-f]{40}|[0-9a-f]{64}");

  /** Where a reference may live: a screenshot or freeze reference under {@code .baselines/}. */
  static final Pattern REFERENCE_PATH =
      Pattern.compile(
          "^\\.baselines/(?:[^/]+/)*(?:__screenshots__/[^/].*|testing/browser/freezes/[^/].*)\\.ref$");

  /** Which other files a record may hold: a route ledger or a renderer provenance file. */
  static final Pattern FILE_PATH =
      Pattern.compile("^(?:[^/]+/)*testing/browser/(?:routes\\.json|renderer\\.txt)$");

  /** The prefix of the text a key is the sha256 of. */
  static final String KEY_PREFIX = "qits screenshot record 1\n";

  /** The operator switch's key, named in refusals. */
  public static final String ENABLED_KEY = "qits.ci.screenshot-records.enabled";

  /** The kind file whose script renders, as this qits-ci packages it. */
  static final String KIND_FILE =
      CiPlatformPipelines.PACKAGED_DIR
          + CiPlatformPipelines.AUTOMATIONS_DIR
          + SCREENSHOT_BASELINES_KIND
          + ".yml";

  /** A release request's backing branch is {@code release/<qualifiedId>}. */
  static final String RELEASE_BRANCH_PREFIX = "release/";

  /** The automation payload field naming the branch the automation ran at. */
  static final String BASE_REF_FIELD = "baseRef";

  /**
   * The exact files a render writes, as full-path matches. Two commits have the same sources when
   * only these differ; any other path, even under a screenshot directory, is a source.
   */
  static final List<Pattern> OUTPUT_PATHS =
      List.of(
          Pattern.compile("\\.baselines/(?:[^/]+/)*__screenshots__/(?:[^/]+/)*[^/]+\\.ref"),
          Pattern.compile(
              "\\.baselines/(?:[^/]+/)*testing/browser/freezes/(?:[^/]+/)*[^/]+\\.ref"),
          Pattern.compile("(?:[^/]+/)*testing/browser/routes\\.json"),
          Pattern.compile("(?:[^/]+/)*testing/browser/renderer\\.txt"));

  static final String GITLINK_MODE = "160000";

  private volatile String kindScriptSha256;

  /** How far {@link #rendererImageOf} follows continued runs back before it gives up. */
  private static final int MAX_CONTINUATIONS = 16;

  @Inject CiScreenshotRecordRepository records;

  @Inject CiScreenshotRecordContentRepository contents;

  @Inject CiRunRepository runs;

  @Inject ObjectMapper objectMapper;

  @Inject CiSourceChanges sourceChanges;

  @ConfigProperty(name = ENABLED_KEY)
  boolean enabled;

  @ConfigProperty(name = "qits.ci.screenshot-records.retention-days")
  int retentionDays;

  /** Whether records are stored and served ({@value #ENABLED_KEY}). */
  public boolean enabled() {
    return enabled;
  }

  /** The reason both APIs give while the switch is off. */
  public static String switchedOff() {
    return "screenshot records are switched off (" + ENABLED_KEY + ")";
  }

  // --- who may write, and with which renderer ---------------------------------------------------

  /** Whether this run may write records: only a {@code screenshot-baselines} automation run. */
  public boolean mayRecord(CiRun run) {
    if (!CiAutomationComposer.EVENT.equals(run.triggerEventName)) {
      return false;
    }
    JsonNode kind = payloadField(run, CiAutomationComposer.KIND_FIELD);
    return kind != null && SCREENSHOT_BASELINES_KIND.equals(kind.asText());
  }

  /**
   * The release request a run belongs to, as its backing branch {@code release/<qualifiedId>}: a QA
   * run's branch, an automation run's {@code baseRef}, or a release run's request id. Null for any
   * other run, or when the value is not a release branch.
   */
  public String releaseBranchOf(CiRun run) {
    String branch = null;
    if (CiRunService.RELEASE_REQUEST_EVENT_NAME.equals(run.triggerEventName)) {
      branch = run.branch;
    } else if (CiAutomationComposer.EVENT.equals(run.triggerEventName)) {
      JsonNode baseRef = payloadField(run, BASE_REF_FIELD);
      branch = baseRef != null && baseRef.isTextual() ? baseRef.asText() : null;
    } else if (CiReleaseComposer.RELEASE_EVENT.equals(run.triggerEventName)
        && run.releaseRequestQualifiedId != null) {
      // qits-projects names the backing branch release/<qualifiedId>; the tag deleted it by now.
      branch = RELEASE_BRANCH_PREFIX + run.releaseRequestQualifiedId;
    }
    return branch != null
            && branch.startsWith(RELEASE_BRANCH_PREFIX)
            && branch.length() > RELEASE_BRANCH_PREFIX.length()
        ? branch
        : null;
  }

  private JsonNode payloadField(CiRun run, String field) {
    if (run.triggerEventPayload == null) {
      return null;
    }
    try {
      JsonNode root = objectMapper.readTree(run.triggerEventPayload);
      return root == null ? null : root.get(field);
    } catch (IOException | RuntimeException notJson) {
      return null;
    }
  }

  /**
   * The renderer image of a run: the ci-slot digest pinned by the run that started its lease. A
   * continued run executes in its predecessor's container, so this follows {@code
   * continuedFromRunId} back to the run with none. Null when that run pinned no digest, or the chain
   * cannot be read to its start.
   */
  public String rendererImageOf(CiRun run) {
    return QuarkusTransaction.requiringNew()
        .call(
            () -> {
              CiRun starter = run;
              Set<String> seen = new HashSet<>();
              while (starter != null && starter.continuedFromRunId != null) {
                if (!seen.add(starter.id) || seen.size() > MAX_CONTINUATIONS) {
                  return null;
                }
                starter = runs.findById(starter.continuedFromRunId);
              }
              if (starter == null) {
                return null;
              }
              String pin = StepImages.decode(starter.stepImages).get(CiSlot.IMAGE_TAG);
              return pin != null && DIGEST_PIN.matcher(pin).matches() ? pin : null;
            });
  }

  /** sha256 of the screenshot-baselines kind file packaged in this qits-ci. */
  public String kindScriptSha256() {
    String sha = kindScriptSha256;
    if (sha == null) {
      sha = sha256(
          CiPlatformPipelines.read(KIND_FILE).getBytes(java.nio.charset.StandardCharsets.UTF_8));
      kindScriptSha256 = sha;
    }
    return sha;
  }

  /** Whether a changed file is a render output; a gitlink never is. */
  public static boolean isOutput(CiSourceChanges.Change change) {
    if (GITLINK_MODE.equals(change.oldMode()) || GITLINK_MODE.equals(change.newMode())) {
      return false;
    }
    return matchesOutput(change.path())
        && (change.oldPath() == null || matchesOutput(change.oldPath()));
  }

  private static boolean matchesOutput(String path) {
    for (Pattern output : OUTPUT_PATHS) {
      if (output.matcher(path).matches()) {
        return true;
      }
    }
    return false;
  }

  // --- the body ---------------------------------------------------------------------------------

  /**
   * Reads and checks a submission. Throws {@link BadRequestException} naming the first problem.
   * Walks the tree rather than binding, so a message can say which entry is wrong.
   */
  public CiScreenshotRecordSubmission parse(byte[] body) {
    JsonNode root;
    try {
      root = objectMapper.readTree(body);
    } catch (IOException e) {
      throw new BadRequestException("The screenshot record body is not JSON");
    }
    if (root == null || !root.isObject()) {
      throw new BadRequestException("The screenshot record body must be a JSON object");
    }
    JsonNode refs = root.get("references");
    JsonNode fileNodes = root.get("files");
    String sourcesTree = text(root.get("sourcesTree"));
    if (sourcesTree == null || !TREE.matcher(sourcesTree).matches()) {
      throw new BadRequestException("sourcesTree must be a git tree id: 40 or 64 lowercase hex");
    }
    String scriptSha = text(root.get("scriptSha256"));
    if (scriptSha == null || !HEX64.matcher(scriptSha).matches()) {
      throw new BadRequestException("scriptSha256 must be 64 lowercase hex");
    }
    if (refs == null || !refs.isArray()) {
      throw new BadRequestException("references must be an array");
    }
    if (fileNodes == null || !fileNodes.isArray()) {
      throw new BadRequestException("files must be an array");
    }
    if (refs.size() > MAX_REFERENCES) {
      throw new BadRequestException(
          "A record holds at most " + MAX_REFERENCES + " references; this one has " + refs.size());
    }
    if (fileNodes.size() > MAX_FILES) {
      throw new BadRequestException(
          "A record holds at most " + MAX_FILES + " files; this one has " + fileNodes.size());
    }
    Set<String> paths = new HashSet<>();
    List<Reference> references = new ArrayList<>(refs.size());
    for (int i = 0; i < refs.size(); i++) {
      String where = "references[" + i + "]";
      JsonNode ref = refs.get(i);
      if (!ref.isObject()) {
        throw new BadRequestException(where + " must be an object");
      }
      String path = path(ref.get("path"), where, paths);
      if (!REFERENCE_PATH.matcher(path).matches()) {
        throw new BadRequestException(
            where
                + ".path must be a .ref file under .baselines/, in __screenshots__/ or"
                + " testing/browser/freezes/: '"
                + path
                + "'");
      }
      JsonNode sha = ref.get("sha256");
      if (sha == null || !sha.isTextual() || !HEX64.matcher(sha.asText()).matches()) {
        throw new BadRequestException(where + ".sha256 must be 64 lowercase hex");
      }
      JsonNode size = ref.get("size");
      if (size == null || !size.isIntegralNumber() || !size.canConvertToLong() || size.asLong() < 0) {
        throw new BadRequestException(where + ".size must be a whole number of at least 0");
      }
      references.add(new Reference(path, sha.asText(), size.asLong()));
    }
    List<File> files = new ArrayList<>(fileNodes.size());
    for (int i = 0; i < fileNodes.size(); i++) {
      String where = "files[" + i + "]";
      JsonNode file = fileNodes.get(i);
      if (!file.isObject()) {
        throw new BadRequestException(where + " must be an object");
      }
      String path = path(file.get("path"), where, paths);
      if (!FILE_PATH.matcher(path).matches()) {
        throw new BadRequestException(
            where + ".path must be a testing/browser/routes.json or renderer.txt: '" + path + "'");
      }
      JsonNode content = file.get("content");
      if (content == null || !content.isTextual()) {
        throw new BadRequestException(where + ".content must be a base64 string");
      }
      byte[] bytes;
      try {
        bytes = Base64.getDecoder().decode(content.asText());
      } catch (IllegalArgumentException e) {
        throw new BadRequestException(where + ".content is not valid base64");
      }
      if (bytes.length > MAX_FILE_BYTES) {
        throw new BadRequestException(
            where + " (" + path + ") is " + bytes.length + " bytes; at most " + MAX_FILE_BYTES);
      }
      // Re-encoded, so one set of bytes has one spelling in the canonical document.
      files.add(new File(path, Base64.getEncoder().encodeToString(bytes)));
    }
    return new CiScreenshotRecordSubmission(sourcesTree, scriptSha, references, files);
  }

  private static String text(JsonNode node) {
    return node != null && node.isTextual() ? node.asText() : null;
  }

  /** The key of a sources tree and a script: sha256 of the text the CLI hashes. */
  public static String keyOf(String sourcesTree, String scriptSha256) {
    return sha256(
        (KEY_PREFIX + "sources " + sourcesTree + "\nscript " + scriptSha256 + "\n")
            .getBytes(java.nio.charset.StandardCharsets.UTF_8));
  }

  /** 400 unless the key is the one the submission's tree and script give. */
  public static void requireKey(String key, CiScreenshotRecordSubmission submission) {
    String derived = keyOf(submission.sourcesTree(), submission.scriptSha256());
    if (!derived.equals(key)) {
      throw new BadRequestException(
          "The key is not the key of sourcesTree and scriptSha256 (" + derived + ")");
    }
  }

  private static String path(JsonNode node, String where, Set<String> seen) {
    if (node == null || !node.isTextual() || node.asText().isEmpty()) {
      throw new BadRequestException(where + ".path must be a non-empty string");
    }
    String path = node.asText();
    if (path.startsWith("/") || path.indexOf('\\') >= 0 || path.indexOf('\0') >= 0) {
      throw new BadRequestException(
          where + ".path must be relative, with '/' separators: '" + path + "'");
    }
    for (String segment : path.split("/", -1)) {
      if (segment.isEmpty() || segment.equals("..") || segment.equals(".")) {
        throw new BadRequestException(
            where + ".path has an empty, '.' or '..' segment: '" + path + "'");
      }
      String lower = segment.toLowerCase(java.util.Locale.ROOT);
      if (lower.startsWith(".git") || lower.equals("node_modules") || lower.equals(".config")) {
        throw new BadRequestException(
            where + ".path has a .git*, node_modules or .config segment: '" + path + "'");
      }
    }
    if (!seen.add(path)) {
      throw new BadRequestException(where + ".path appears twice: '" + path + "'");
    }
    return path;
  }

  // --- storing and reading ----------------------------------------------------------------------

  /** What a record is stored under, all of it taken from the run. */
  public record Binding(
      String runId,
      String projectId,
      String repoName,
      String releaseBranch,
      String commitSha,
      String rendererImage) {}

  /**
   * The answer to a write: what was stored, and another run's row in the same request that holds
   * other outputs for the key, or null. A disagreement is stored too, so it blocks reuse.
   */
  public record Stored(CiScreenshotRecordStoredDto stored, CiScreenshotRecord disagreeing) {}

  /**
   * Stores a run's record for a key: the content once per hash, and the run's row, replacing the
   * run's own earlier row for the key and never another run's.
   */
  @Transactional
  public Stored put(Binding binding, String key, CiScreenshotRecordSubmission submission) {
    byte[] canonical = canonical(submission);
    String contentSha = sha256(canonical);
    String kindSha = kindScriptSha256();
    // One writer at a time per scope, so a disagreement is always seen.
    contents
        .getEntityManager()
        .createNativeQuery("select 1 from (select pg_advisory_xact_lock(hashtextextended(?1, 0))) l")
        .setParameter(
            1,
            String.join(
                "\n",
                binding.projectId(),
                binding.repoName(),
                binding.releaseBranch(),
                key,
                binding.rendererImage(),
                kindSha))
        .getSingleResult();
    Instant now = Instant.now();
    contents.insertIfAbsent(
        contentSha,
        gzip(canonical),
        submission.references().size(),
        submission.files().size(),
        now);
    records.findByRunAndKey(binding.runId(), key).ifPresent(records::delete);
    // The delete must reach the database before the insert: the (run, key) unique key.
    records.flush();
    CiScreenshotRecord disagreeing =
        records
            .listFor(
                binding.projectId(),
                binding.repoName(),
                binding.releaseBranch(),
                key,
                binding.rendererImage(),
                kindSha)
            .stream()
            .filter(held -> !held.contentSha256.equals(contentSha))
            .findFirst()
            .orElse(null);
    CiScreenshotRecord row = new CiScreenshotRecord();
    row.id = Ids.newId();
    row.projectId = binding.projectId();
    row.repoName = binding.repoName();
    row.releaseBranch = binding.releaseBranch();
    row.recordKey = key;
    row.rendererImage = binding.rendererImage();
    row.kindScriptSha256 = kindSha;
    row.contentSha256 = contentSha;
    row.runId = binding.runId();
    row.commitSha = binding.commitSha();
    row.sourcesTree = submission.sourcesTree();
    row.scriptSha256 = submission.scriptSha256();
    row.createdAt = now;
    records.persist(row);
    if (disagreeing != null) {
      LOG.warnf(
          "Run %s recorded screenshots %s for %s/%s %s key %s, but run %s at %s recorded %s: the"
              + " key is not reused while they disagree",
          binding.runId(), contentSha, binding.projectId(), binding.repoName(),
          binding.releaseBranch(), key,
          disagreeing.runId, disagreeing.commitSha, disagreeing.contentSha256);
    } else {
      LOG.infof(
          "Run %s recorded screenshots %s for %s/%s %s key %s (%d references, %d files)",
          binding.runId(), contentSha, binding.projectId(), binding.repoName(),
          binding.releaseBranch(), key,
          submission.references().size(), submission.files().size());
    }
    return new Stored(
        new CiScreenshotRecordStoredDto(
            key,
            contentSha,
            binding.commitSha(),
            binding.rendererImage(),
            binding.runId(),
            submission.references().size(),
            submission.files().size()),
        disagreeing);
  }

  /**
   * The record a reading run may use: ALL rows of its repository, its release request, the key, its
   * renderer and this qits-ci's kind script. 404 when there are none; 409 when their contents
   * differ; 404 again unless every row's writer commit has the reader's sources. Fail closed: a row
   * that cannot be checked means render, never a partial answer.
   */
  public CiScreenshotRecordDto find(
      String projectId,
      String repoName,
      String repoId,
      String releaseBranch,
      String key,
      String rendererImage,
      String readerCommit) {
    String kindSha = kindScriptSha256();
    List<CiScreenshotRecord> rows =
        QuarkusTransaction.requiringNew()
            .call(
                () ->
                    records.listFor(
                        projectId, repoName, releaseBranch, key, rendererImage, kindSha));
    if (rows.isEmpty()) {
      throw new NotFoundException("no screenshot record of these sources in " + releaseBranch);
    }
    Set<String> hashes = new LinkedHashSet<>();
    rows.forEach(r -> hashes.add(r.contentSha256));
    if (hashes.size() > 1) {
      StringBuilder detail = new StringBuilder();
      for (CiScreenshotRecord r : rows) {
        if (!detail.isEmpty()) {
          detail.append("; ");
        }
        detail.append("run ").append(r.runId).append(" at ").append(r.commitSha)
            .append(" recorded ").append(r.contentSha256);
      }
      LOG.warnf(
          "The screenshot records of %s/%s %s key %s disagree: %s",
          projectId, repoName, releaseBranch, key, detail);
      throw new ConflictException("the screenshot records of these sources disagree: " + detail);
    }
    Set<String> checked = new HashSet<>();
    for (CiScreenshotRecord row : rows) {
      if (checked.add(row.commitSha) && !sameSources(repoId, readerCommit, row.commitSha)) {
        throw new NotFoundException(
            "the screenshot record written at "
                + row.commitSha
                + " could not be verified for the sources of "
                + readerCommit
                + "; render again");
      }
    }
    CiScreenshotRecordContent content =
        QuarkusTransaction.requiringNew().call(() -> contents.findById(hashes.iterator().next()));
    if (content == null) {
      throw new IllegalStateException("screenshot_record names missing content " + hashes);
    }
    return answer(rows, content);
  }

  /**
   * Whether the writer's commit has the reader's sources: the same commit, or the git host's
   * complete diff of the two touches only output paths and no gitlink. A git host error is no.
   */
  boolean sameSources(String repoId, String readerCommit, String writerCommit) {
    if (readerCommit.equals(writerCommit)) {
      return true;
    }
    return sourceChanges
        .between(repoId, readerCommit, writerCommit)
        .map(changes -> !changes.truncated() && changes.files().stream().allMatch(CiScreenshotRecords::isOutput))
        .orElse(false);
  }

  /** The record as the API answers it: its rows' writers and the content's lists. */
  CiScreenshotRecordDto answer(List<CiScreenshotRecord> rows, CiScreenshotRecordContent content) {
    CiScreenshotRecordSubmission lists = read(gunzip(content.body));
    CiScreenshotRecord newest = rows.get(0);
    return new CiScreenshotRecordDto(
        newest.recordKey,
        newest.rendererImage,
        newest.releaseBranch,
        newest.sourcesTree,
        newest.scriptSha256,
        content.contentSha256,
        rows.stream()
            .map(
                r ->
                    new CiScreenshotRecordDto.Writer(
                        r.runId, r.commitSha, r.sourcesTree, r.createdAt))
            .toList(),
        lists.references(),
        lists.files());
  }

  // --- retention --------------------------------------------------------------------------------

  /** Daily: deletes old records, then content no record uses. */
  @Scheduled(
      every = "24h",
      delayed = "10m",
      concurrentExecution = Scheduled.ConcurrentExecution.SKIP)
  void purgeTick() {
    try {
      purge(Instant.now());
    } catch (RuntimeException e) {
      LOG.warnf("Screenshot record retention failed, next try in a day: %s", e.getMessage());
    }
  }

  /** Deletes records older than the retention as of {@code now}, then unused content. */
  @Transactional
  public void purge(Instant now) {
    long gone = records.deleteCreatedBefore(now.minus(Duration.ofDays(retentionDays)));
    int unused = contents.deleteUnused();
    if (gone > 0 || unused > 0) {
      LOG.infof(
          "Screenshot record retention: %d records older than %d days and %d unused contents"
              + " deleted",
          gone, retentionDays, unused);
    }
  }

  // --- the canonical document -------------------------------------------------------------------

  /**
   * The canonical document: references then files, each sorted by path, fields in a fixed order,
   * no whitespace. Written by hand so no mapper setting can change its bytes.
   */
  static byte[] canonical(CiScreenshotRecordSubmission submission) {
    List<Reference> refs = new ArrayList<>(submission.references());
    refs.sort(Comparator.comparing(Reference::path));
    List<File> files = new ArrayList<>(submission.files());
    files.sort(Comparator.comparing(File::path));
    ByteArrayOutputStream out = new ByteArrayOutputStream();
    try (JsonGenerator json = new JsonFactory().createGenerator(out)) {
      json.writeStartObject();
      json.writeArrayFieldStart("references");
      for (Reference ref : refs) {
        json.writeStartObject();
        json.writeStringField("path", ref.path());
        json.writeStringField("sha256", ref.sha256());
        json.writeNumberField("size", ref.size());
        json.writeEndObject();
      }
      json.writeEndArray();
      json.writeArrayFieldStart("files");
      for (File file : files) {
        json.writeStartObject();
        json.writeStringField("path", file.path());
        json.writeStringField("content", file.content());
        json.writeEndObject();
      }
      json.writeEndArray();
      json.writeEndObject();
    } catch (IOException e) {
      throw new UncheckedIOException(e);
    }
    return out.toByteArray();
  }

  private CiScreenshotRecordSubmission read(byte[] canonical) {
    JsonNode root;
    try {
      root = objectMapper.readTree(canonical);
    } catch (IOException e) {
      throw new IllegalStateException("screenshot_record_content holds unreadable JSON", e);
    }
    List<Reference> refs = new ArrayList<>();
    for (JsonNode ref : root.path("references")) {
      refs.add(
          new Reference(ref.path("path").asText(), ref.path("sha256").asText(), ref.path("size").asLong()));
    }
    List<File> files = new ArrayList<>();
    for (JsonNode file : root.path("files")) {
      files.add(new File(file.path("path").asText(), file.path("content").asText()));
    }
    return new CiScreenshotRecordSubmission(null, null, refs, files);
  }

  static String sha256(byte[] bytes) {
    try {
      return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes));
    } catch (NoSuchAlgorithmException e) {
      throw new IllegalStateException(e);
    }
  }

  private static byte[] gzip(byte[] bytes) {
    ByteArrayOutputStream out = new ByteArrayOutputStream(bytes.length / 4 + 64);
    try (GZIPOutputStream gz = new GZIPOutputStream(out)) {
      gz.write(bytes);
    } catch (IOException e) {
      throw new UncheckedIOException(e);
    }
    return out.toByteArray();
  }

  private static byte[] gunzip(byte[] bytes) {
    try (GZIPInputStream gz = new GZIPInputStream(new ByteArrayInputStream(bytes))) {
      return gz.readAllBytes();
    } catch (IOException e) {
      throw new IllegalStateException("screenshot_record_content holds unreadable gzip", e);
    }
  }
}
