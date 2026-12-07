package eu.wohlben.qits.ci.control;

import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * The {@code contracts:} section of {@code .config/qits/release.yml} (qits-620): a provider's golden
 * masters and a consumer's pacts, declared as facts — where the tree is and which package
 * ecosystems to produce — and packed and published by the platform.
 *
 * <pre>{@code
 * contracts:
 *   application: qits-landing
 *   golden-masters: { from: golden-masters/, packages: [maven, npm] }
 *   entities: docs/entities.json
 *   routes: { from: src/testing/browser/freezes }
 *   pacts:
 *     qits-projects-service: { packages: [maven] }
 *   provider: qits-landing-service
 *   mirror:
 *     repository: qits-platform-access-monorepo
 *     framework: pact-js
 *     excluded:
 *       qits-system-service: "the CLI has no system verbs"
 *       qits-workspaces-service:
 *         getAgentActiveProcess: "a live terminal view, not a command"
 * }</pre>
 *
 * <h2>{@code provider:} names the provider this repository's consumers pact against (qits-3172)</h2>
 *
 * <p>A pact names its provider by repository name, and a provider verifies the pacts named for it.
 * A repository that takes another's place — qits-githost-goservice replaces qits-githost-service —
 * is verified against the pacts its consumers already publish for the repository it replaces, so
 * it declares that name here: {@code provider: qits-githost-service}. Declaring it is also how a Go
 * repository says it is a pact provider: the Go provider test (qits-integrations-golib's {@code
 * contracts.Verify}) reads this key and fetches the published pacts of every deployed and rollback
 * consumer version for that name ({@code qits artifacts fetch deployed-pacts}). A repository that
 * is verified under its own name may declare its own name. The key names no package and changes
 * no coordinate: this repository's own pact packages are still named by its own repository name.
 *
 * <h2>{@code mirror:} names the consumer whose pacts must match these (qits-2465)</h2>
 *
 * <p>Two consumers that front the same platform — the landing app and the {@code qits} CLI — are
 * meant to make the same calls, and {@code mirror:} says so: {@code repository} is the counterpart
 * consumer's repository name, {@code framework} the pact framework THIS repository records with
 * (one of {@link PactParityAdapter#ADAPTERS}'s names, checked by {@link CiPactParity} rather than
 * here, so an unknown one is a red QA run and not a run that never exists), and {@code excluded}
 * the counterpart's operations this repository deliberately does not make, each with its reason:
 * a string excludes a whole provider, a mapping excludes one {@code operationId} per key. A blank
 * reason is refused — an exclusion is a decision somebody has to be able to read. Without the key
 * nothing is checked; the check itself is {@link CiPactParity}'s javadoc.
 *
 * <h2>{@code entities:} rides the golden-masters bundle</h2>
 *
 * <p>{@code entities:} (qits-1945) is the optional repository-relative path to the entity exposure
 * map a service's {@code EntityExposureTest} writes (qits-arch-rules), by convention {@code
 * docs/entities.json}. It is handed to {@code contract-docs} as {@code --entities <path>} alongside
 * {@code --from}, because the map rides the {@code @contracts} bundle that command builds — which
 * exists only when {@code golden-masters:} is declared — so the key is refused without one. It names
 * no package of its own: there is no {@code entities} ecosystem and no coordinate, only a file
 * folded into the bundle {@code golden-masters:} already produces.
 *
 * <h2>{@code database:} rides the golden-masters bundle too</h2>
 *
 * <p>{@code database:} (qits-2014) is the optional repository-relative directory holding {@code
 * qits database diagram}'s {@code docs/database/*.md}. Like {@code entities:}, it is handed to
 * {@code contract-docs} as {@code --database <dir>} and bundled as {@code database/} with an index
 * — it rides the {@code @contracts} bundle, so the key is refused without {@code golden-masters:}
 * for the identical reason.
 *
 * <h2>{@code routes:} is a docs site, and lives here rather than under {@code artifacts:}</h2>
 *
 * <p>{@code routes:} (qits-1948) names the repository-relative directory of a frontend's recorded
 * route freezes — the HTTP exchanges its browser tests replay — and the release slot's postlude
 * publishes it as the docs site {@code @routes/<application>}, through {@code qits artifacts
 * publish docs submit --dir <from> --if-changed}. It takes {@code from:} and nothing else: there is
 * no ecosystem and no coordinate, the site's name is derived from {@code application:} exactly as
 * the {@code @contracts} bundle's is, and so the key is refused without one like every other key
 * here.
 *
 * <p>It lives under {@code contracts:} and not under {@code artifacts:} on purpose, for the reason
 * {@code @contracts} does. An {@code artifacts:} entry is announced — it is a row the release join
 * owes, and an artifact that published nothing is a missing row — while a routes site is
 * <b>published only when its content changed</b>, a decision the CLI's {@code --if-changed} makes
 * from the tree's content hash at publish time. An unchanged release publishes nothing, which an
 * announcement row cannot express, so the site has no row at all: like the contract docs, it is
 * documentation the release carries, not a deliverable it promises.
 *
 * <p><b>The directory may hold only references in git (qits-3013).</b> A repository with {@code
 * .baselines/} at its root keeps its freezes in qits-artifacts' blob store, gitignored, with one
 * {@code .baselines/<path>.ref} each, so the release checkout has no freeze under {@code from:}.
 * The postlude therefore pulls {@code <from>/**} back into place (guarded by {@code [ -d
 * .baselines ]}) immediately before the publish; the references stay under {@code .baselines/} and
 * never enter the site, and the pulled bytes are the committed ones, so {@code --if-changed}
 * decides exactly as it did for committed files.
 *
 * <h2>Pacts are keyed by the provider's repository name, and picked by file name</h2>
 *
 * <p>A consumer keeps every pact flat in {@value #PACTS_DIRECTORY}, one file per provider, named
 * {@code <consumer repository>_<provider repository>.json}. An entry under {@code pacts:} names the
 * provider's repository, and its package holds exactly the files {@code pacts/*_<key>.json} — the
 * CLI picks them by name — so a change to one provider's pact never publishes, and so never bumps,
 * another provider's package. A repository name, never an application name, because one
 * component can have a frontend and a service and the application name does not say which.
 *
 * <h2>The coordinate rule lives here and nowhere else</h2>
 *
 * <p>Every package's coordinate is derived ONCE, by {@link #coordinate}, and handed to the CLI as
 * {@code --name}; the CLI never re-derives it. It is the grammar qits-546 published by hand:
 *
 * <pre>
 * golden-masters  maven  eu.wohlben.qits:&lt;app&gt;-golden-masters
 * golden-masters  npm    &#64;qits/&lt;short(app)&gt;-golden-masters
 * pacts(provider) maven  eu.wohlben.qits:&lt;consumer repo&gt;-pacts-&lt;provider repo&gt;
 * pacts(provider) npm    &#64;qits/&lt;short(consumer repo)&gt;-pacts-&lt;provider repo&gt;
 * golden-masters  go     &lt;app&gt;-golden-masters
 * pacts(provider) go     &lt;consumer repo&gt;-pacts-&lt;provider repo&gt;
 * </pre>
 *
 * <p>A {@code go} coordinate is the module path below the platform's module prefix {@code
 * qits.<QITS_DOMAIN>/} (epic qits-3101): the prefix holds the platform's domain, which this class
 * never sees and no coordinate may spell, so the CLI adds it. A Go provider requires {@code
 * qits.<QITS_DOMAIN>/<consumer repo>-pacts-<provider repo>} in its {@code go.mod}, which is how the
 * {@code go-service} recipe finds the consumers whose deployed pacts it verifies.
 *
 * <p>Golden masters keep the provider's APPLICATION name ({@code application:}); a pact package is
 * named by the two REPOSITORY names, the consumer's being the repository the release runs for.
 * {@code short(x)} drops ONE leading {@code qits-}, and only on the consumer's side. {@code
 * CiContractsTest} pins the coordinates, so a change here that moves one of them is a red test
 * rather than a new artifact nobody consumes.
 *
 * <p><b>Every contract package is {@code if-changed} by definition</b>, which is why {@code
 * publish:} is refused anywhere inside the section rather than offered: there is no second policy
 * for it to choose.
 *
 * @param application the application whose contracts these are — the consumer for pacts, the
 *     provider for golden masters
 * @param goldenMasters the golden-masters tree, or null when none is declared
 * @param pacts the pact packages by provider repository, in declared order, empty when none
 * @param entities the repository-relative path to the entity exposure map, or null when none is
 *     declared; never present without {@code goldenMasters}
 * @param database the repository-relative directory holding {@code qits database diagram}'s
 *     output, or null when none is declared; never present without {@code goldenMasters}
 * @param routesFrom the repository-relative directory of the recorded route freezes published as
 *     the {@code @routes/<application>} docs site, or null when {@code routes:} is not declared
 * @param mirror the counterpart consumer whose pacts must match these, or null when {@code mirror:}
 *     is not declared
 * @param provider the repository name this repository is verified as by its consumers' pacts, or
 *     null when {@code provider:} is not declared
 */
public record CiContracts(
    String application,
    Source goldenMasters,
    Map<String, Source> pacts,
    String entities,
    String database,
    String routesFrom,
    Mirror mirror,
    String provider) {

  /** The group every contract package's maven coordinate is in. */
  static final String GROUP = "eu.wohlben.qits";

  /** The npm scope every contract package's npm name is in. */
  static final String NPM_SCOPE = "@qits/";

  static final String KEY = "contracts";

  private static final String APPLICATION_KEY = "application";
  private static final String GOLDEN_MASTERS_KEY = "golden-masters";
  private static final String PACTS_KEY = "pacts";
  private static final String ENTITIES_KEY = "entities";
  private static final String DATABASE_KEY = "database";
  private static final String ROUTES_KEY = "routes";
  private static final String FROM_KEY = "from";
  private static final String PACKAGES_KEY = "packages";
  private static final String MIRROR_KEY = "mirror";
  private static final String PROVIDER_KEY = "provider";
  private static final String REPOSITORY_KEY = "repository";
  private static final String FRAMEWORK_KEY = "framework";
  private static final String EXCLUDED_KEY = "excluded";

  /** What an application name, the section's own, may be. */
  static final String APPLICATION = "[a-z][a-z0-9-]*";

  /**
   * What a pact's provider key may be: a repository name, which ends in its role (the wrapper's
   * AGENTS.md lists the roles). A Go repository carries the language on the role (owner ruling,
   * epic qits-3101): {@code qits-githost-goservice}.
   */
  static final String PROVIDER_REPOSITORY =
      "[a-z][a-z0-9-]*-(service|frontend|app|daemon|oci|cli|javalib|jslib"
          + "|goservice|godaemon|gocli|golib)";

  /** The one directory every pact sits in, flat. */
  static final String PACTS_DIRECTORY = "pacts/";

  /**
   * What {@code mirror.repository} may be: a repository name. Looser than {@link
   * #PROVIDER_REPOSITORY} on purpose — a consumer may be a {@code monorepo}, which no provider is.
   */
  static final String MIRROR_REPOSITORY = "[a-z][a-z0-9-]*";

  public CiContracts {
    pacts = Collections.unmodifiableMap(new LinkedHashMap<>(pacts));
  }

  /**
   * One declared tree.
   *
   * @param from the repository-relative directory the tree is packed from; for pacts always
   *     {@value #PACTS_DIRECTORY}, from which the CLI picks the provider's files by name
   * @param packages the ecosystems to produce, in declared order, never empty
   */
  public record Source(String from, List<Ecosystem> packages) {

    public Source {
      packages = List.copyOf(packages);
    }
  }

  /**
   * The path of one consumer's pact with one provider — the flat naming {@link #PACTS_DIRECTORY}
   * states, spelled once.
   */
  static String pactPath(String consumerRepository, String providerRepository) {
    return PACTS_DIRECTORY + consumerRepository + "_" + providerRepository + ".json";
  }

  /**
   * The {@code mirror:} declaration (qits-2465).
   *
   * @param repository the counterpart consumer's repository name
   * @param framework the pact framework this repository records with, as declared — or null when
   *     none is; {@link CiPactParity} decides whether it names an adapter
   * @param excluded the counterpart's operations this repository does not make, by provider
   *     repository, in declared order, empty when none
   */
  public record Mirror(String repository, String framework, Map<String, Exclusion> excluded) {

    public Mirror {
      excluded = Collections.unmodifiableMap(new LinkedHashMap<>(excluded));
    }

    /** Whether this repository declared that it does not make {@code operationId} of {@code provider}. */
    public boolean excludes(String provider, String operationId) {
      Exclusion exclusion = excluded.get(provider);
      return exclusion != null
          && (exclusion.reason() != null || exclusion.operations().containsKey(operationId));
    }
  }

  /**
   * One provider's exclusion: the whole provider ({@code reason} set, {@code operations} empty) or
   * named operations ({@code reason} null, each operationId with its own reason).
   */
  public record Exclusion(String reason, Map<String, String> operations) {

    public Exclusion {
      operations = Collections.unmodifiableMap(new LinkedHashMap<>(operations));
    }
  }

  /** The package ecosystems this qits-ci produces. A closed list; more arrive with languages. */
  public enum Ecosystem {
    MAVEN("maven", CiArtifact.Type.MAVEN),
    NPM("npm", CiArtifact.Type.NPM),
    GO("go", CiArtifact.Type.GO);

    private final String declared;
    private final CiArtifact.Type type;

    Ecosystem(String declared, CiArtifact.Type type) {
      this.declared = declared;
      this.type = type;
    }

    /** How a file spells it, and how the CLI's {@code --ecosystem} does. */
    public String declared() {
      return declared;
    }

    /** The artifact type the package is announced as. */
    public CiArtifact.Type type() {
      return type;
    }

    static Ecosystem of(String keyword) {
      for (Ecosystem ecosystem : values()) {
        if (ecosystem.declared.equals(keyword)) {
          return ecosystem;
        }
      }
      return null;
    }
  }

  /** What a tree is. The declared spelling is the CLI's {@code --kind}. */
  public enum Kind {
    GOLDEN_MASTERS(GOLDEN_MASTERS_KEY),
    PACTS(PACTS_KEY);

    private final String declared;

    Kind(String declared) {
      this.declared = declared;
    }

    public String declared() {
      return declared;
    }
  }

  /**
   * One package the platform produces: one (kind, provider, ecosystem).
   *
   * @param kind golden masters or pacts
   * @param provider the provider repository a pact is with, {@code ""} for golden masters
   * @param ecosystem the package's ecosystem
   * @param name the derived coordinate
   * @param from the tree it is packed from
   */
  public record Package(Kind kind, String provider, Ecosystem ecosystem, String name, String from) {

    /** The package as an ordinary artifact declaration — always {@code if-changed}. */
    public CiArtifact artifact() {
      return new CiArtifact(
          ecosystem.type(), name, CiArtifact.Publish.IF_CHANGED, CiArtifact.Section.CONTRACTS);
    }
  }

  /**
   * Every package this declaration produces: golden masters first, then each provider's pacts in
   * declared order, each in its declared ecosystem order. That is the order the postlude publishes
   * them in and the order they are appended to the composed {@code artifacts:} block.
   *
   * @param repository the consumer's repository name — the repository this release is for — which
   *     names its pact packages
   */
  public List<Package> packages(String repository) {
    List<Package> packages = new ArrayList<>(goldenMasterPackages());
    for (Map.Entry<String, Source> pact : pacts.entrySet()) {
      for (Ecosystem ecosystem : pact.getValue().packages()) {
        packages.add(
            new Package(
                Kind.PACTS,
                pact.getKey(),
                ecosystem,
                coordinate(Kind.PACTS, repository, pact.getKey(), ecosystem),
                pact.getValue().from()));
      }
    }
    return List.copyOf(packages);
  }

  /** The golden-masters packages alone — what {@code contract-docs} lists. */
  public List<Package> goldenMasterPackages() {
    List<Package> packages = new ArrayList<>();
    if (goldenMasters != null) {
      for (Ecosystem ecosystem : goldenMasters.packages()) {
        packages.add(
            new Package(
                Kind.GOLDEN_MASTERS,
                "",
                ecosystem,
                coordinate(Kind.GOLDEN_MASTERS, application, "", ecosystem),
                goldenMasters.from()));
      }
    }
    return List.copyOf(packages);
  }

  /**
   * THE coordinate rule. See the class javadoc; {@code CiContractsTest} pins its live outputs.
   *
   * @param owner the application for golden masters, the consumer repository for pacts
   * @param provider the pact's provider repository, ignored for golden masters
   */
  static String coordinate(Kind kind, String owner, String provider, Ecosystem ecosystem) {
    String suffix = kind == Kind.GOLDEN_MASTERS ? "-golden-masters" : "-pacts-" + provider;
    return switch (ecosystem) {
      case MAVEN -> GROUP + ":" + owner + suffix;
      case NPM -> NPM_SCOPE + shortName(owner) + suffix;
      case GO -> owner + suffix;
    };
  }

  /** The application with ONE leading {@code qits-} removed, if it has one. */
  static String shortName(String application) {
    return application.startsWith("qits-") ? application.substring("qits-".length()) : application;
  }

  // --- parsing -----------------------------------------------------------------------------------

  /**
   * Parses the section, strictly: an unknown key at any level, a missing or malformed {@code
   * application}, a section with neither tree, an empty or duplicate or unknown {@code packages}
   * entry, an {@code entities:} that is not a relative, downward {@code .json} path or that is
   * declared without {@code golden-masters:}, a {@code database:} that is not a relative, downward
   * directory or that is declared without {@code golden-masters:}, a {@code routes:} that is not
   * exactly {@code { from: <relative, downward directory> }}, a {@code mirror:} without a {@code
   * repository} or with a blank exclusion reason, and {@code publish:} anywhere inside are all
   * {@link CiConfigException}s naming the file.
   */
  static CiContracts parse(Object raw, String configPath) {
    String where = configPath + ": '" + KEY + "'";
    if (!(raw instanceof Map<?, ?> map)) {
      throw new CiConfigException(
          where
              + " must be a mapping of { application, golden-masters, entities, database, routes,"
              + " pacts, mirror, provider }, got: "
              + CiConfigSchema.typeOf(raw));
    }
    refusePublish(map, configPath, KEY);
    requireKeys(
        map,
        Set.of(
            APPLICATION_KEY,
            GOLDEN_MASTERS_KEY,
            ENTITIES_KEY,
            DATABASE_KEY,
            ROUTES_KEY,
            PACTS_KEY,
            MIRROR_KEY,
            PROVIDER_KEY),
        configPath,
        KEY,
        "'application', 'golden-masters', 'entities', 'database', 'routes', 'pacts', 'mirror' and"
            + " 'provider'");
    Object app = map.get(APPLICATION_KEY);
    if (!(app instanceof String application) || !application.matches(APPLICATION)) {
      throw new CiConfigException(
          configPath
              + ": "
              + KEY
              + "."
              + APPLICATION_KEY
              + " is "
              + (app == null ? "missing" : "'" + app + "'")
              + " — it is the application whose contracts these are, "
              + APPLICATION);
    }
    if (!map.containsKey(GOLDEN_MASTERS_KEY)
        && !map.containsKey(PACTS_KEY)
        && !map.containsKey(ROUTES_KEY)) {
      throw new CiConfigException(
          where
              + " declares none of '"
              + GOLDEN_MASTERS_KEY
              + "', '"
              + PACTS_KEY
              + "' or '"
              + ROUTES_KEY
              + "' — omit the section, or name the trees this repository publishes");
    }
    Source goldenMasters =
        map.containsKey(GOLDEN_MASTERS_KEY)
            ? source(map.get(GOLDEN_MASTERS_KEY), configPath, KEY + "." + GOLDEN_MASTERS_KEY)
            : null;
    String entities =
        map.containsKey(ENTITIES_KEY) ? entities(map, goldenMasters, configPath) : null;
    String database =
        map.containsKey(DATABASE_KEY) ? database(map, goldenMasters, configPath) : null;
    String routesFrom =
        map.containsKey(ROUTES_KEY) ? routes(map.get(ROUTES_KEY), configPath) : null;
    Map<String, Source> pacts = new LinkedHashMap<>();
    if (map.containsKey(PACTS_KEY)) {
      Object rawPacts = map.get(PACTS_KEY);
      String pactsWhere = KEY + "." + PACTS_KEY;
      if (!(rawPacts instanceof Map<?, ?> byProvider) || byProvider.isEmpty()) {
        throw new CiConfigException(
            configPath
                + ": "
                + pactsWhere
                + " must be a non-empty mapping keyed by provider repository, e.g."
                + " qits-projects-service: { packages: [maven] }, got: "
                + CiConfigSchema.typeOf(rawPacts));
      }
      refusePublish(byProvider, configPath, pactsWhere);
      for (Map.Entry<?, ?> pact : byProvider.entrySet()) {
        if (!(pact.getKey() instanceof String provider) || !provider.matches(PROVIDER_REPOSITORY)) {
          throw new CiConfigException(
              configPath
                  + ": "
                  + pactsWhere
                  + " names provider '"
                  + pact.getKey()
                  + "' — a provider is the provider's REPOSITORY name, ending in its role (e.g."
                  + " qits-projects-service), and its pacts are the files "
                  + PACTS_DIRECTORY
                  + "*_<provider>.json; an application name is no longer accepted");
        }
        pacts.put(provider, pactSource(pact.getValue(), configPath, pactsWhere + "." + provider));
      }
    }
    Mirror mirror = map.containsKey(MIRROR_KEY) ? mirror(map.get(MIRROR_KEY), configPath) : null;
    String provider = map.containsKey(PROVIDER_KEY) ? provider(map.get(PROVIDER_KEY), configPath) : null;
    return new CiContracts(
        application, goldenMasters, pacts, entities, database, routesFrom, mirror, provider);
  }

  /**
   * The {@code provider:} value: a repository name ending in its role, {@link #PROVIDER_REPOSITORY}.
   */
  private static String provider(Object raw, String configPath) {
    if (!(raw instanceof String provider) || !provider.matches(PROVIDER_REPOSITORY)) {
      throw new CiConfigException(
          configPath
              + ": "
              + KEY
              + "."
              + PROVIDER_KEY
              + " is "
              + (raw instanceof String ? "'" + raw + "'" : CiConfigSchema.typeOf(raw))
              + " — it is the repository name this repository's consumers write their pacts"
              + " against, ending in its role (e.g. qits-githost-service)");
    }
    return provider;
  }

  /**
   * The {@code mirror:} mapping: {@code repository} required and a repository name, {@code
   * framework} an optional non-blank string (whether it names an adapter is {@link CiPactParity}'s
   * question), {@code excluded} an optional mapping of provider repository to a reason or to a
   * mapping of operationId to a reason, every reason non-blank.
   */
  private static Mirror mirror(Object raw, String configPath) {
    String where = KEY + "." + MIRROR_KEY;
    if (!(raw instanceof Map<?, ?> map)) {
      throw new CiConfigException(
          configPath
              + ": "
              + where
              + " must be a mapping of { repository, framework, excluded }, got: "
              + CiConfigSchema.typeOf(raw));
    }
    requireKeys(
        map,
        Set.of(REPOSITORY_KEY, FRAMEWORK_KEY, EXCLUDED_KEY),
        configPath,
        where,
        "'repository', 'framework' and 'excluded'");
    Object repo = map.get(REPOSITORY_KEY);
    if (!(repo instanceof String repository) || !repository.matches(MIRROR_REPOSITORY)) {
      throw new CiConfigException(
          configPath
              + ": "
              + where
              + "."
              + REPOSITORY_KEY
              + " is "
              + (repo == null ? "missing" : "'" + repo + "'")
              + " — it is the counterpart consumer's repository name, "
              + MIRROR_REPOSITORY);
    }
    String framework = null;
    if (map.containsKey(FRAMEWORK_KEY)) {
      Object declared = map.get(FRAMEWORK_KEY);
      if (!(declared instanceof String named) || named.isBlank()) {
        throw new CiConfigException(
            configPath
                + ": "
                + where
                + "."
                + FRAMEWORK_KEY
                + " must be the name of this repository's pact framework, e.g. pact-js, got: "
                + CiConfigSchema.typeOf(declared));
      }
      framework = named.trim();
    }
    Map<String, Exclusion> excluded = new LinkedHashMap<>();
    if (map.containsKey(EXCLUDED_KEY)) {
      String excludedWhere = where + "." + EXCLUDED_KEY;
      if (!(map.get(EXCLUDED_KEY) instanceof Map<?, ?> byProvider)) {
        throw new CiConfigException(
            configPath
                + ": "
                + excludedWhere
                + " must be a mapping keyed by provider repository, got: "
                + CiConfigSchema.typeOf(map.get(EXCLUDED_KEY)));
      }
      for (Map.Entry<?, ?> entry : byProvider.entrySet()) {
        if (!(entry.getKey() instanceof String provider) || !provider.matches(PROVIDER_REPOSITORY)) {
          throw new CiConfigException(
              configPath
                  + ": "
                  + excludedWhere
                  + " names provider '"
                  + entry.getKey()
                  + "' — a provider is the provider's REPOSITORY name, ending in its role");
        }
        String providerWhere = excludedWhere + "." + provider;
        if (entry.getValue() instanceof Map<?, ?> byOperation) {
          if (byOperation.isEmpty()) {
            throw new CiConfigException(
                configPath
                    + ": "
                    + providerWhere
                    + " excludes no operation — give the provider a reason, or name operations");
          }
          Map<String, String> operations = new LinkedHashMap<>();
          for (Map.Entry<?, ?> operation : byOperation.entrySet()) {
            if (!(operation.getKey() instanceof String operationId) || operationId.isBlank()) {
              throw new CiConfigException(
                  configPath
                      + ": "
                      + providerWhere
                      + " names operation '"
                      + operation.getKey()
                      + "' — an operation is its operationId");
            }
            operations.put(
                operationId,
                reason(operation.getValue(), configPath, providerWhere + "." + operationId));
          }
          excluded.put(provider, new Exclusion(null, operations));
        } else {
          excluded.put(
              provider, new Exclusion(reason(entry.getValue(), configPath, providerWhere), Map.of()));
        }
      }
    }
    return new Mirror(repository, framework, excluded);
  }

  /** An exclusion's reason: a non-blank string, because an exclusion is a decision to be read. */
  private static String reason(Object raw, String configPath, String where) {
    if (!(raw instanceof String reason) || reason.isBlank()) {
      throw new CiConfigException(
          configPath
              + ": "
              + where
              + " must be the reason it is excluded, a non-blank string, got: "
              + (raw instanceof String ? "a blank string" : CiConfigSchema.typeOf(raw)));
    }
    return reason.trim();
  }

  /**
   * The {@code routes:} mapping: {@code { from }} and nothing else, {@code from} a non-blank,
   * relative, downward directory — the same rule as {@code golden-masters.from}, since both become
   * a path argument of the release step. {@code publish:} is refused like everywhere in the section:
   * the site is {@code --if-changed} by definition.
   */
  private static String routes(Object raw, String configPath) {
    String where = KEY + "." + ROUTES_KEY;
    if (!(raw instanceof Map<?, ?> map)) {
      throw new CiConfigException(
          configPath
              + ": "
              + where
              + " must be a mapping of { from }, e.g. { from: src/testing/browser/freezes }, got: "
              + CiConfigSchema.typeOf(raw));
    }
    refusePublish(map, configPath, where);
    requireKeys(map, Set.of(FROM_KEY), configPath, where, "'from'");
    return CiReleaseSlotParser.requireDownward(
        map.get(FROM_KEY), configPath, where + "." + FROM_KEY);
  }

  /**
   * The {@code entities:} path: a non-blank, relative, downward {@code .json} path, and refused
   * without {@code golden-masters:} — the entity exposure map rides the {@code @contracts} bundle
   * {@code contract-docs} builds from {@code golden-masters.from}, so there is nothing to ride
   * without one.
   */
  private static String entities(Map<?, ?> map, Source goldenMasters, String configPath) {
    String what = KEY + "." + ENTITIES_KEY;
    if (goldenMasters == null) {
      throw new CiConfigException(
          configPath
              + ": "
              + what
              + " is declared without '"
              + GOLDEN_MASTERS_KEY
              + "' — the entity exposure map is packed into the golden-masters docs bundle, so it"
              + " needs that tree declared too");
    }
    String path =
        CiReleaseSlotParser.requireDownward(map.get(ENTITIES_KEY), configPath, "'" + what + "'");
    if (!path.endsWith(".json")) {
      throw new CiConfigException(
          configPath
              + ": "
              + what
              + " is '"
              + path
              + "' — it is the path to the entity exposure map EntityExposureTest writes, and must"
              + " end in .json");
    }
    return path;
  }

  /**
   * The {@code database:} directory: a non-blank, relative, downward path, kept as written (a
   * trailing slash or none), and refused without {@code golden-masters:} for {@link #entities}'s
   * reason — {@code qits database diagram}'s output rides the same {@code @contracts} bundle.
   */
  private static String database(Map<?, ?> map, Source goldenMasters, String configPath) {
    String what = KEY + "." + DATABASE_KEY;
    if (goldenMasters == null) {
      throw new CiConfigException(
          configPath
              + ": "
              + what
              + " is declared without '"
              + GOLDEN_MASTERS_KEY
              + "' — the database diagram directory is packed into the golden-masters docs bundle,"
              + " so it needs that tree declared too");
    }
    return CiReleaseSlotParser.requireDownward(map.get(DATABASE_KEY), configPath, "'" + what + "'");
  }

  /**
   * One pact entry: {@code { packages }} and nothing else. The tree is always {@value
   * #PACTS_DIRECTORY}; {@code from:} is refused with the migration it needs.
   */
  private static Source pactSource(Object raw, String configPath, String where) {
    if (!(raw instanceof Map<?, ?> map)) {
      throw new CiConfigException(
          configPath
              + ": "
              + where
              + " must be a mapping of { packages }, got: "
              + CiConfigSchema.typeOf(raw));
    }
    refusePublish(map, configPath, where);
    if (map.containsKey(FROM_KEY)) {
      throw new CiConfigException(
          configPath
              + ": "
              + where
              + " declares '"
              + FROM_KEY
              + "' — pacts are no longer packed from a directory of their own: keep every pact flat"
              + " in "
              + PACTS_DIRECTORY
              + " named <consumer repository>_<provider repository>.json, and drop '"
              + FROM_KEY
              + "'");
    }
    requireKeys(map, Set.of(PACKAGES_KEY), configPath, where, "'packages'");
    return new Source(PACTS_DIRECTORY, packages(map.get(PACKAGES_KEY), configPath, where));
  }

  private static Source source(Object raw, String configPath, String where) {
    if (!(raw instanceof Map<?, ?> map)) {
      throw new CiConfigException(
          configPath
              + ": "
              + where
              + " must be a mapping of { from, packages }, got: "
              + CiConfigSchema.typeOf(raw));
    }
    refusePublish(map, configPath, where);
    requireKeys(map, Set.of(FROM_KEY, PACKAGES_KEY), configPath, where, "'from' and 'packages'");
    String from =
        CiReleaseSlotParser.requireDownward(
            map.get(FROM_KEY), configPath, where + "." + FROM_KEY);
    return new Source(from, packages(map.get(PACKAGES_KEY), configPath, where));
  }

  private static List<Ecosystem> packages(Object rawPackages, String configPath, String where) {
    if (!(rawPackages instanceof List<?> list) || list.isEmpty()) {
      throw new CiConfigException(
          configPath
              + ": "
              + where
              + "."
              + PACKAGES_KEY
              + " must be a non-empty list of ecosystems, e.g. [maven, npm], got: "
              + CiConfigSchema.typeOf(rawPackages));
    }
    Set<Ecosystem> packages = new LinkedHashSet<>();
    for (Object element : list) {
      Ecosystem ecosystem = element instanceof String keyword ? Ecosystem.of(keyword) : null;
      if (ecosystem == null) {
        throw new CiConfigException(
            configPath
                + ": "
                + where
                + "."
                + PACKAGES_KEY
                + " names '"
                + element
                + "' — this qits-ci packages maven, npm and go");
      }
      if (!packages.add(ecosystem)) {
        throw new CiConfigException(
            configPath + ": " + where + "." + PACKAGES_KEY + " names '" + element + "' twice");
      }
    }
    return List.copyOf(packages);
  }

  private static void refusePublish(Map<?, ?> map, String configPath, String where) {
    if (map.containsKey(CiArtifact.PUBLISH_KEY)) {
      throw new CiConfigException(
          configPath
              + ": "
              + where
              + " declares "
              + CiArtifact.PUBLISH_KEY
              + " — every contract package is "
              + CiArtifact.Publish.IF_CHANGED.declared()
              + " by definition, so the key is not offered");
    }
  }

  private static void requireKeys(
      Map<?, ?> map, Set<String> allowed, String configPath, String where, String vocabulary) {
    for (Object key : map.keySet()) {
      if (!(key instanceof String name) || !allowed.contains(name)) {
        throw new CiConfigException(
            configPath
                + ": "
                + where
                + " declares an unknown key '"
                + key
                + "' — it declares only "
                + vocabulary);
      }
    }
  }
}
