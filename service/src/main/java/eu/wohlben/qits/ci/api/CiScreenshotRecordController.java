package eu.wohlben.qits.ci.api;

import eu.wohlben.qits.ci.control.CiRunService;
import eu.wohlben.qits.ci.control.CiScreenshotRecords;
import eu.wohlben.qits.ci.dto.CiScreenshotRecordDto;
import eu.wohlben.qits.ci.dto.CiScreenshotRecordStoredDto;
import eu.wohlben.qits.ci.dto.CiScreenshotRecordSubmission;
import eu.wohlben.qits.ci.entity.CiRun;
import eu.wohlben.qits.ci.entity.CiRunStatus;
import eu.wohlben.qits.ci.error.BadRequestException;
import eu.wohlben.qits.ci.error.CiException;
import eu.wohlben.qits.ci.error.ConflictException;
import eu.wohlben.qits.ci.error.ForbiddenException;
import eu.wohlben.qits.ci.error.NotFoundException;
import eu.wohlben.qits.ci.idp.CallerSubject;
import eu.wohlben.qits.ci.idp.RunCommissions;
import eu.wohlben.qits.ci.targethost.CiSlotSpecs;
import io.quarkus.security.identity.SecurityIdentity;
import jakarta.annotation.security.RolesAllowed;
import jakarta.inject.Inject;
import jakarta.ws.rs.Consumes;
import jakarta.ws.rs.GET;
import jakarta.ws.rs.PUT;
import jakarta.ws.rs.Path;
import jakarta.ws.rs.PathParam;
import jakarta.ws.rs.Produces;
import jakarta.ws.rs.core.MediaType;
import java.io.IOException;
import java.io.InputStream;
import java.util.HashMap;
import java.util.Map;
import org.eclipse.microprofile.openapi.annotations.Operation;
import org.eclipse.microprofile.openapi.annotations.media.Content;
import org.eclipse.microprofile.openapi.annotations.media.Schema;
import org.eclipse.microprofile.openapi.annotations.parameters.RequestBody;
import org.eclipse.microprofile.openapi.annotations.responses.APIResponse;
import org.jboss.logging.Logger;

/**
 * Screenshot records (qits-3449): a release request's screenshot-baselines automation stores the
 * outputs of a complete screenshot render, and a later run of the same request with the same sources
 * and renderer reads them instead of rendering. A record never leaves its release request.
 *
 * <p>Both APIs take only the run's own ci-run token, while the run is RUNNING, checked as {@code
 * CiReportController.submit} checks it: a bad key 400, an unknown run 404, another run's token 403,
 * a run not running 409. Repository, release request, commit, run id and renderer image all come
 * from the run's row, and the kind script's hash from this qits-ci; the caller sends only the key,
 * its sources tree and script (checked against the key) and the outputs. A read serves the record
 * only when every writer's commit has the reader's sources, as the git host's diff says.
 */
@Path("/runs")
@Produces(MediaType.APPLICATION_JSON)
public class CiScreenshotRecordController {

  private static final Logger LOG = Logger.getLogger(CiScreenshotRecordController.class);

  /** The largest body accepted: 16 MiB. */
  static final int MAX_BODY_BYTES = 16 * 1024 * 1024;

  static final String NO_DIGEST =
      "the run pinned no renderer image digest, so its screenshots cannot be recorded";

  static final String NO_RELEASE_REQUEST =
      "the run belongs to no release request, so it has no screenshot records";

  @Inject CiRunService runService;

  @Inject CiScreenshotRecords records;

  @Inject RunCommissions commissions;

  @Inject SecurityIdentity identity;

  @PUT
  @Path("/{runId}/screenshot-records/{key}")
  @RolesAllowed("qits:ci-run")
  @Consumes(MediaType.WILDCARD)
  @Operation(
      operationId = "putRunScreenshotRecord",
      summary =
          "Record the outputs of a complete screenshot render for a sources key (a run's own"
              + " ci-run token only)")
  @RequestBody(
      required = true,
      content = @Content(schema = @Schema(implementation = CiScreenshotRecordSubmission.class)))
  @APIResponse(responseCode = "200", description = "Stored, replacing this run's earlier record of the key")
  @APIResponse(
      responseCode = "400",
      description =
          "A bad key or body, a key that is not derived from sourcesTree and scriptSha256, or a"
              + " path outside the allowed outputs")
  @APIResponse(
      responseCode = "403",
      description =
          "The token is not this run's, or the run is not a screenshot-baselines automation")
  @APIResponse(responseCode = "404", description = "No such run")
  @APIResponse(
      responseCode = "409",
      description =
          "The run is not RUNNING, names no repository or release request, pinned no renderer"
              + " digest, or records are switched off; or the record was stored but other outputs are"
              + " recorded for the key in this release request")
  @APIResponse(responseCode = "413", description = "The body is larger than 16 MiB")
  public CiScreenshotRecordStoredDto put(
      @PathParam("runId") String runId, @PathParam("key") String key, InputStream body) {
    CiRun run = boundRunningRun(runId, key);
    if (!records.enabled()) {
      throw new ConflictException(CiScreenshotRecords.switchedOff());
    }
    if (!records.mayRecord(run)) {
      throw new ForbiddenException(
          "Run "
              + runId
              + " may not record screenshots: only a release request's screenshot-baselines"
              + " automation may");
    }
    requireRepository(run, true);
    String releaseBranch = records.releaseBranchOf(run);
    if (releaseBranch == null) {
      throw new ConflictException(NO_RELEASE_REQUEST);
    }
    String renderer = records.rendererImageOf(run);
    if (renderer == null) {
      throw new ConflictException(NO_DIGEST);
    }
    CiScreenshotRecordSubmission submission = records.parse(readBounded(body));
    CiScreenshotRecords.requireKey(key, submission);
    CiScreenshotRecords.Binding binding =
        new CiScreenshotRecords.Binding(
            run.id, run.projectId, run.repoName, releaseBranch, commitOf(run), renderer);
    CiScreenshotRecords.Stored stored = records.put(binding, key, submission);
    if (stored.disagreeing() != null) {
      throw new ConflictException(
          "recorded, but other outputs are recorded for this key; it is not reused while they"
              + " disagree (run "
              + stored.disagreeing().runId
              + " at "
              + stored.disagreeing().commitSha
              + " recorded "
              + stored.disagreeing().contentSha256
              + ")");
    }
    return stored.stored();
  }

  @GET
  @Path("/{runId}/screenshot-records/{key}")
  @RolesAllowed("qits:ci-run")
  @Operation(
      operationId = "getRunScreenshotRecord",
      summary =
          "The recorded outputs of a screenshot render for the run's repository and release"
              + " request, a sources key and the run's renderer image (a run's own ci-run token"
              + " only)")
  @APIResponse(
      responseCode = "200",
      description =
          "The record, with every run that wrote it; each writer's commit has these sources")
  @APIResponse(responseCode = "400", description = "A bad key")
  @APIResponse(responseCode = "403", description = "The token is not this run's")
  @APIResponse(
      responseCode = "404",
      description =
          "No such run, no release request or renderer digest on the run, no record of these"
              + " sources in the request, a record whose sources could not be verified, or records"
              + " are switched off")
  @APIResponse(
      responseCode = "409",
      description = "The run is not RUNNING, or the records of these sources disagree")
  public CiScreenshotRecordDto get(@PathParam("runId") String runId, @PathParam("key") String key) {
    CiRun run = boundRunningRun(runId, key);
    if (!records.enabled()) {
      throw new NotFoundException(CiScreenshotRecords.switchedOff());
    }
    requireRepository(run, false);
    String releaseBranch = records.releaseBranchOf(run);
    if (releaseBranch == null) {
      throw new NotFoundException(NO_RELEASE_REQUEST);
    }
    String renderer = records.rendererImageOf(run);
    if (renderer == null) {
      throw new NotFoundException(NO_DIGEST);
    }
    return records.find(
        run.projectId, run.repoName, run.repoId, releaseBranch, key, renderer, commitOf(run));
  }

  /** The key, the run, its token binding and its status, in {@code submit}'s order. */
  private CiRun boundRunningRun(String runId, String key) {
    if (key == null || !CiScreenshotRecords.HEX64.matcher(key).matches()) {
      throw new BadRequestException("A screenshot record key is 64 lowercase hex; got '" + key + "'");
    }
    CiRun run = runService.requireRun(runId);
    String caller = CallerSubject.of(identity);
    String bound = commissions.tokenSubjectOf(runId);
    if (bound == null || !bound.equals(caller)) {
      LOG.warnf(
          "Refused a screenshot record call for run %s: the caller is subject '%s', and the run's"
              + " ci-run token is '%s'",
          runId, caller, bound == null ? "(none held)" : bound);
      throw new ForbiddenException("This token is not run " + runId + "'s");
    }
    if (run.status != CiRunStatus.RUNNING) {
      throw new ConflictException(
          "Run " + runId + " is " + run.status + "; screenshot records are used only while it runs");
    }
    return run;
  }

  /** A run with no (project, repository) pair cannot be keyed: 409 to write, 404 to read. */
  private static void requireRepository(CiRun run, boolean writing) {
    if (run.projectId != null && run.repoName != null) {
      return;
    }
    String reason = "the run names no project and repository, so it has no screenshot records";
    throw writing ? new ConflictException(reason) : new NotFoundException(reason);
  }

  /** The commit the run's worktree was made at: the fold, for an automation run. */
  private static String commitOf(CiRun run) {
    Map<String, String> env = new HashMap<>();
    if (run.triggerEventName != null) {
      env.put("QITS_EVENT_NAME", run.triggerEventName);
    }
    if (run.triggerEventPayload != null) {
      env.put("QITS_EVENT_PAYLOAD", run.triggerEventPayload);
    }
    return CiSlotSpecs.worktreeSha(run.commitSha, env);
  }

  private static byte[] readBounded(InputStream body) {
    if (body == null) {
      return new byte[0];
    }
    try (body) {
      byte[] bytes = body.readNBytes(MAX_BODY_BYTES + 1);
      if (bytes.length > MAX_BODY_BYTES) {
        throw new CiException(
            413, "A screenshot record body is at most " + MAX_BODY_BYTES + " bytes");
      }
      return bytes;
    } catch (IOException e) {
      throw new BadRequestException("The body could not be read: " + e.getMessage());
    }
  }
}
