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
 * Screenshot records (qits-3449): per (repository, sources key, renderer image), the outputs of one
 * complete screenshot render, so a later run with the same sources can skip the render.
 *
 * <p>The API's checks (key, run binding, status) are {@code CiScreenshotRecordController}'s. This
 * class holds what follows: who may write, the renderer image a run used, the body's rules, the
 * canonical document, storage and retention.
 */
@ApplicationScoped
public class CiScreenshotRecords {

  private static final Logger LOG = Logger.getLogger(CiScreenshotRecords.class);

  /** A key, a sha256: 64 lowercase hex. */
  public static final Pattern HEX64 = Pattern.compile("[0-9a-f]{64}");

  /** A renderer image pinned by digest. */
  static final Pattern DIGEST_PIN = Pattern.compile(".+@sha256:[0-9a-f]{64}");

  /** The automation kind that may write records besides a QA run. */
  public static final String SCREENSHOT_BASELINES_KIND = "screenshot-baselines";

  public static final int MAX_REFERENCES = 200_000;

  public static final int MAX_FILES = 100;

  /** The operator switch's key, named in refusals. */
  public static final String ENABLED_KEY = "qits.ci.screenshot-records.enabled";

  /** How far {@link #rendererImageOf} follows continued runs back before it gives up. */
  private static final int MAX_CONTINUATIONS = 16;

  @Inject CiScreenshotRecordRepository records;

  @Inject CiScreenshotRecordContentRepository contents;

  @Inject CiRunRepository runs;

  @Inject ObjectMapper objectMapper;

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

  /**
   * Whether this run may write records: a release request's QA run ({@code ReleaseRequestChanged})
   * or a {@code screenshot-baselines} automation run.
   */
  public boolean mayRecord(CiRun run) {
    if (CiRunService.RELEASE_REQUEST_EVENT_NAME.equals(run.triggerEventName)) {
      return true;
    }
    if (!CiAutomationComposer.EVENT.equals(run.triggerEventName)
        || run.triggerEventPayload == null) {
      return false;
    }
    try {
      JsonNode kind = objectMapper.readTree(run.triggerEventPayload).get(CiAutomationComposer.KIND_FIELD);
      return kind != null && SCREENSHOT_BASELINES_KIND.equals(kind.asText());
    } catch (IOException | RuntimeException notJson) {
      return false;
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
      // Re-encoded, so one set of bytes has one spelling in the canonical document.
      files.add(new File(path, Base64.getEncoder().encodeToString(bytes)));
    }
    return new CiScreenshotRecordSubmission(references, files);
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
    }
    if (!seen.add(path)) {
      throw new BadRequestException(where + ".path appears twice: '" + path + "'");
    }
    return path;
  }

  // --- storing and reading ----------------------------------------------------------------------

  /** What a record is stored under, all of it taken from the run. */
  public record Binding(
      String runId, String projectId, String repoName, String commitSha, String rendererImage) {}

  /**
   * Stores a run's record for a key: the content once per hash, and the run's row, replacing an
   * earlier row of the same run and key.
   */
  @Transactional
  public CiScreenshotRecordStoredDto put(
      Binding binding, String key, CiScreenshotRecordSubmission submission) {
    byte[] canonical = canonical(submission);
    String contentSha = sha256(canonical);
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
    CiScreenshotRecord row = new CiScreenshotRecord();
    row.id = Ids.newId();
    row.projectId = binding.projectId();
    row.repoName = binding.repoName();
    row.recordKey = key;
    row.rendererImage = binding.rendererImage();
    row.contentSha256 = contentSha;
    row.runId = binding.runId();
    row.commitSha = binding.commitSha();
    row.createdAt = now;
    records.persist(row);
    LOG.infof(
        "Run %s recorded screenshots %s for %s/%s key %s (%d references, %d files)",
        binding.runId(),
        contentSha,
        binding.projectId(),
        binding.repoName(),
        key,
        submission.references().size(),
        submission.files().size());
    return new CiScreenshotRecordStoredDto(
        key,
        contentSha,
        binding.commitSha(),
        binding.rendererImage(),
        binding.runId(),
        submission.references().size(),
        submission.files().size());
  }

  /**
   * The record for a repository, key and renderer. 404 when there is none; 409 when the rows name
   * more than one content (a render that is not deterministic).
   */
  @Transactional
  public CiScreenshotRecordDto find(
      String projectId, String repoName, String key, String rendererImage) {
    List<CiScreenshotRecord> rows = records.listFor(projectId, repoName, key, rendererImage);
    if (rows.isEmpty()) {
      throw new NotFoundException("no screenshot record for these sources and this renderer");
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
      throw new ConflictException("the screenshot records for this key disagree: " + detail);
    }
    CiScreenshotRecordContent content = contents.findById(hashes.iterator().next());
    if (content == null) {
      throw new IllegalStateException("screenshot_record names missing content " + hashes);
    }
    return answer(rows, content);
  }

  /** The record as the API answers it: its rows' writers and the content's lists. */
  CiScreenshotRecordDto answer(List<CiScreenshotRecord> rows, CiScreenshotRecordContent content) {
    CiScreenshotRecordSubmission lists = read(gunzip(content.body));
    CiScreenshotRecord newest = rows.get(0);
    return new CiScreenshotRecordDto(
        newest.recordKey,
        newest.rendererImage,
        content.contentSha256,
        rows.stream()
            .map(r -> new CiScreenshotRecordDto.Writer(r.runId, r.commitSha, r.createdAt))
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
    return new CiScreenshotRecordSubmission(refs, files);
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
