package eu.wohlben.qits.ci.bus;

import eu.wohlben.qits.ci.events.BuildFailed;
import eu.wohlben.qits.ci.events.BuildStatusChanged;
import eu.wohlben.qits.ci.events.BuildSuccessful;
import eu.wohlben.qits.ci.events.SoftwareRelease;
import eu.wohlben.qits.ci.events.SoftwareReleaseUnchanged;
import eu.wohlben.qits.ci.targethost.TargetLeaseChanged;
import io.quarkus.runtime.annotations.RegisterForReflection;

/**
 * What the event bus binds to and from JSON, told to native-image. No code, no bean, nothing at
 * runtime: the annotation is the entire content, and this class exists so that the annotation has
 * somewhere to live that can say why.
 *
 * <p><b>Why nothing registered these automatically.</b> Quarkus registers reflection for the classes
 * <em>it</em> knows are serialized — a REST resource's parameters and return types, a config
 * mapping, whatever the CDI {@code ObjectMapper} is handed. {@code CanonicalJson} builds its
 * <b>own</b> {@code ObjectMapper} by hand, deliberately and permanently: the canonical form is a
 * wire contract another service compares byte-for-byte, so it must not be downstream of any
 * application's {@code ObjectMapperCustomizer} (that class's javadoc argues it in full). Correct,
 * and this is the price — to the build step scanning for what needs reflecting on, that mapper and
 * everything it touches are invisible. Do not "fix" a recurrence by injecting the CDI mapper.
 *
 * <p><b>What it cost, measured on the deployed binary (2026-07-31).</b> Every green build's publish
 * died inside {@code CanonicalJson}'s writer with Jackson's {@code No serializer found for class
 * eu.wohlben.qits.ci.events.BuildSuccessful … native image, you may need to configure reflection} —
 * no properties discovered, because a record with no reflection metadata has no components to find.
 * The throw happens while the envelope is being built, so the event never reached the outbox either:
 * not a delayed delivery, a lost one, with a single WARN per green run to say so. The JVM suite and
 * the fast-jar {@code CiPackagedSurfaceIT} were green throughout and <b>structurally had to be</b> —
 * on a JVM every one of these types reflects fine, so there is no assertion either could have made
 * that would have failed. This is the fourth member of the family {@code AGENTS.md} names, green on
 * JVM and dead in native, and the first that is missing metadata rather than a config default.
 *
 * <p><b>Why these types.</b> They are the whole of what crosses the wire: {@link BuildSuccessful} is
 * serialized on the way out and deserialized on the way back in (the round trip is one service),
 * {@link SoftwareRelease} is serialized on the way out and never read back here — qits-ci publishes
 * that name and subscribes to nothing under it, and {@link SoftwareReleaseUnchanged} (qits-3598)
 * likewise — and the PUT body and the frame are the library's
 * own (below). A listener for a second event type needs
 * its class added here, and {@code EventWireReflectionTest} asserts that against the registered
 * listener beans rather than leaving it to be remembered.
 *
 * <p><b>The git host's events are not on this list (qits-3177).</b> {@code SCMPublishCommit} and
 * the other ref moves reach the generic trigger engine, which <em>walks</em> payloads with {@code
 * readTree} and owes no registration. Nothing here binds them, and this service no longer depends
 * on the git host's vocabulary jar, which has no home once the Java git host retires. A listener
 * that ever binds one transcribes it as a local record, as {@link RepositoryRenamed} is, and
 * registers it here.
 *
 * <p><b>{@link RepositoryRenamed} is the entry that buys the binary something today</b>, and it is
 * the ordinary case this list is for rather than an exception to any of the above. It is qits-projects'
 * event, transcribed into a local record here because that service publishes no vocabulary jar, and
 * {@code RepositoryRenamedListener} <em>binds</em> it with {@code CanonicalJson.payloadTo} — five
 * fields, all of them read. Unregistered, the binary would fail that bind on every rename, WARN once
 * and settle the event as poison, and this service's stale rows would stay stale with the repair
 * silently never running. That the record is declared in this repository rather than arriving in a
 * jar changes nothing: the registration is a statement about this image.
 *
 * <p><b>{@link ReleaseRequestStateChanged} and {@link ApprovalRequirementChanged} are two more of
 * qits-projects' events bound the same way</b> (epic qits-732): their listeners end a CI slot held for
 * a release whose request will not release, or now waits on a person. Unregistered, every bind would
 * fail in the binary and every held slot would sit out its window instead of ending at its gate —
 * slower, never wrong, and silent, which is the reason they are here.
 *
 * <p><b>{@link BuildStatusChanged} is the publish-only case at its most expensive</b>, which is why
 * it is named rather than left to the paragraph below. It is serialized on the way out and never
 * read back here, exactly like {@link SoftwareRelease} — but where a green build publishes one event
 * and a release a handful, this one publishes on every transition of every run, so an unregistered
 * record would be a throw or a mangled payload several times per run rather than once, and the run
 * lifecycle a mirror is built on would simply never arrive.
 *
 * <p><b>{@link TargetLeaseChanged} is the one foreign payload this service BINDS</b> besides {@link
 * RepositoryRenamed}: qits-system's lease events, transcribed (epic qits-1481), are decoded into that
 * record by the bus's own mapper for {@code targethost/TargetLeaseEvents}, so the record is a
 * reflection target exactly as a published one is. The eleven runner lifecycle events that used to
 * sit here went with the CI runner.
 *
 * <p><b>An event this service only publishes is exactly as dependent on this list</b>, which is
 * worth stating because "nothing binds it back" reads like a reason to skip it. The failure is on
 * the writing side: {@code CanonicalJson} finds a record's components by reflection, so an
 * unregistered one serializes as a Jackson error or, worse, as a payload missing what the mix-in was
 * supposed to hide.
 *
 * <p><b>The library's own wire types are no longer here (qits-2055).</b> {@code EventEnvelope}
 * (the PUT body), {@code EventFrame} (what arrives on {@code /events/stream}), {@code EventPage} and
 * the private mix-in {@code CanonicalJson$QitsEventMixin} — whose absence once published {@code
 * eventId} inside a payload, silently — are registered by qits-eventstream's own Quarkus extension
 * at build time, as is every {@code QitsEvent} implementor in the index. This list keeps this
 * image's event records anyway, because it costs nothing and covers a record in a jar the index
 * does not reach. The library's {@code eventstream-publish} readiness check self-tests the whole
 * path at boot, so a binary that cannot serialise an envelope never goes ready.
 *
 * <p><b>The trigger engine adds nothing here, and that is worth stating rather than leaving to be
 * rediscovered</b> — it is the natural worry in this repository, since the engine parses YAML from
 * other repositories and JSON from other services on every frame. Neither reflects on a type of ours.
 * The trigger files go through SnakeYAML's {@code SafeConstructor}, which produces {@code java.util}
 * collections and boxed primitives and instantiates no class named by repository content (that is a
 * <em>security</em> property first, and this is the second thing it buys); {@code CiEventTriggerParser}
 * then builds its records by hand from those maps. The event payload is read with {@code readTree}
 * into a {@code JsonNode} and walked — no binding, which is exactly why {@code EventDispatcher} uses
 * the same call to name a frame it could not bind. The only wire type the raw path touches is {@code
 * EventFrame}, which the eventstream extension registers itself. The provenance fields
 * on {@code CiRunDto} are ordinary REST serialization through the CDI mapper, which Quarkus scans.
 *
 * <p>All of this is in {@code service/} because {@code service/} is where every native concession in
 * this repo lives. Eventstream is a published library and {@code ci-events/} is this repo's
 * vocabulary; the deployable is
 * what gets built into an image, so the deployable is what tells the builder about itself.
 */
@RegisterForReflection(
    targets = {
      BuildSuccessful.class,
      BuildFailed.class,
      BuildStatusChanged.class,
      SoftwareRelease.class,
      SoftwareReleaseUnchanged.class,
      RepositoryRenamed.class,
      ReleaseRequestStateChanged.class,
      ApprovalRequirementChanged.class,
      TargetLeaseChanged.class
    })
public final class EventWireReflection {

  private EventWireReflection() {}
}
