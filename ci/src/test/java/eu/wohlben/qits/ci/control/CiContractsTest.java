package eu.wohlben.qits.ci.control;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import eu.wohlben.qits.ci.control.CiContracts.Ecosystem;
import eu.wohlben.qits.ci.control.CiContracts.Kind;
import eu.wohlben.qits.ci.control.CiContracts.Package;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

/**
 * {@link CiContracts}: the {@code contracts:} grammar, and <b>the coordinate rule pinned against the
 * coordinates the estate consumes</b> (pom dependencies, a package.json, a pact loader's
 * classpath), so a rule change that moves one of them must be a red test here, never a quiet new
 * artifact nobody depends on. Golden masters are named by application, pacts by the two
 * repositories.
 */
public class CiContractsTest {

  private static final String PATH = CiReleaseSlotParser.CONFIG_PATH;

  private final CiReleaseSlotParser parser = new CiReleaseSlotParser();

  private CiContracts contracts(String yaml) {
    return parser.parse(PATH, yaml).contracts();
  }

  private CiConfigException refused(String yaml) {
    return assertThrows(CiConfigException.class, () -> parser.parse(PATH, yaml));
  }

  // --- the live coordinates, exactly --------------------------------------------------------------

  @Test
  public void theLiveCoordinatesAreDerivedExactly() {
    CiContracts projects =
        contracts(
            """
            contracts:
              application: qits-projects
              golden-masters: { from: golden-masters/, packages: [maven, npm] }
            """);
    assertEquals(
        List.of("eu.wohlben.qits:qits-projects-golden-masters", "@qits/projects-golden-masters"),
        projects.packages("qits-projects-service").stream().map(Package::name).toList());

    CiContracts workspaces =
        contracts(
            """
            contracts:
              application: qits-workspaces
              pacts:
                qits-projects-service: { packages: [maven] }
            """);
    assertEquals(
        List.of("eu.wohlben.qits:qits-workspaces-service-pacts-qits-projects-service"),
        workspaces.packages("qits-workspaces-service").stream().map(Package::name).toList());

    CiContracts landing =
        contracts(
            """
            contracts:
              application: qits-landing
              pacts:
                qits-projects-service: { packages: [maven] }
                qits-githost-service: { packages: [maven] }
            """);
    assertEquals(
        List.of(
            "eu.wohlben.qits:qits-landing-app-pacts-qits-projects-service",
            "eu.wohlben.qits:qits-landing-app-pacts-qits-githost-service"),
        landing.packages("qits-landing-app").stream().map(Package::name).toList());
  }

  @Test
  public void aGoCoordinateIsTheModulePathBelowThePlatformPrefix() {
    // epic qits-3101: the prefix qits.<QITS_DOMAIN>/ holds the domain, which the CLI adds.
    CiContracts landing =
        contracts(
            """
            contracts:
              application: qits-landing
              golden-masters: { from: golden-masters/, packages: [go] }
              pacts:
                qits-githost-goservice: { packages: [npm, go] }
            """);
    assertEquals(
        List.of(
            "qits-landing-golden-masters",
            "@qits/landing-app-pacts-qits-githost-goservice",
            "qits-landing-app-pacts-qits-githost-goservice"),
        landing.packages("qits-landing-app").stream().map(Package::name).toList());
    assertEquals(
        CiArtifact.Type.GO,
        landing.packages("qits-landing-app").getLast().artifact().type());
  }

  @Test
  public void theNpmRuleDropsOneQitsPrefixFromTheConsumerAndNoneFromTheProvider() {
    assertEquals(
        "@qits/landing-app-pacts-qits-projects-service",
        CiContracts.coordinate(
            Kind.PACTS, "qits-landing-app", "qits-projects-service", Ecosystem.NPM));
    assertEquals(
        "@qits/qits-x-golden-masters",
        CiContracts.coordinate(Kind.GOLDEN_MASTERS, "qits-qits-x", "", Ecosystem.NPM),
        "one prefix, not every prefix");
    assertEquals(
        "@qits/landing-golden-masters",
        CiContracts.coordinate(Kind.GOLDEN_MASTERS, "landing", "", Ecosystem.NPM),
        "an application without the prefix keeps its name");
  }

  @Test
  public void packagesComeGoldenMastersFirstThenEachProviderInDeclaredOrder() {
    CiContracts both =
        contracts(
            """
            contracts:
              application: qits-x
              golden-masters: { from: gm/, packages: [npm, maven] }
              pacts:
                qits-b-service: { packages: [maven] }
                qits-a-frontend: { packages: [npm, maven] }
            """);
    List<Package> packages = both.packages("qits-x-service");
    assertEquals(
        List.of(
            "@qits/x-golden-masters",
            "eu.wohlben.qits:qits-x-golden-masters",
            "eu.wohlben.qits:qits-x-service-pacts-qits-b-service",
            "@qits/x-service-pacts-qits-a-frontend",
            "eu.wohlben.qits:qits-x-service-pacts-qits-a-frontend"),
        packages.stream().map(Package::name).toList());
    assertEquals("qits-b-service", packages.get(2).provider());
    assertEquals("pacts/", packages.get(2).from(), "every pact package packs from the flat pacts/");
    assertEquals("", packages.get(0).provider());
    assertEquals(2, both.goldenMasterPackages().size());
    for (Package contract : packages) {
      assertEquals(CiArtifact.Publish.IF_CHANGED, contract.artifact().publish());
      assertEquals(contract.ecosystem().type(), contract.artifact().type());
    }
  }

  // --- parse errors ------------------------------------------------------------------------------

  @Test
  public void aSectionThatIsNotAMappingOrDeclaresNoTreeIsRefused() {
    assertTrue(refused("contracts: [maven]\n").getMessage().contains("must be a mapping"));
    assertTrue(
        refused("contracts:\n  application: qits-x\n")
            .getMessage()
            .contains("declares none of 'golden-masters', 'pacts' or 'routes'"));
  }

  @Test
  public void theApplicationIsRequiredAndASlug() {
    assertTrue(
        refused("contracts:\n  golden-masters: { from: gm/, packages: [maven] }\n")
            .getMessage()
            .contains("contracts.application is missing"));
    assertTrue(
        refused(
                "contracts:\n  application: Qits_X\n  golden-masters: { from: gm/, packages:"
                    + " [maven] }\n")
            .getMessage()
            .contains("'Qits_X'"));
  }

  @Test
  public void anUnknownKeyAtAnyLevelIsRefused() {
    assertTrue(
        refused(
                "contracts:\n  application: qits-x\n  goldens: { from: gm/, packages: [maven] }\n")
            .getMessage()
            .contains("unknown key 'goldens'"));
    assertTrue(
        refused(
                "contracts:\n  application: qits-x\n  golden-masters: { from: gm/, packages:"
                    + " [maven], dir: x }\n")
            .getMessage()
            .contains("unknown key 'dir'"));
    assertTrue(
        refused(
                "contracts:\n  application: qits-x\n  pacts:\n    qits-p-service: { packages:"
                    + " [maven], to: y }\n")
            .getMessage()
            .contains("unknown key 'to'"));
  }

  @Test
  public void packagesAreANonEmptyDistinctSubsetOfTheClosedList() {
    String cargo =
        refused(
                "contracts:\n  application: qits-x\n  pacts:\n    qits-projects-service:"
                    + " { packages: [maven, cargo] }\n")
            .getMessage();
    assertTrue(
        cargo.contains(
            "contracts.pacts.qits-projects-service.packages names 'cargo' — this qits-ci packages maven,"
                + " npm and go"),
        cargo);
    assertTrue(
        refused(
                "contracts:\n  application: qits-x\n  golden-masters: { from: gm/, packages: [] }\n")
            .getMessage()
            .contains("non-empty list"));
    assertTrue(
        refused(
                "contracts:\n  application: qits-x\n  golden-masters: { from: gm/, packages: [npm,"
                    + " npm] }\n")
            .getMessage()
            .contains("twice"));
  }

  @Test
  public void publishIsNotOfferedAnywhereInside() {
    for (String yaml :
        new String[] {
          "contracts:\n  application: qits-x\n  publish: always\n  golden-masters: { from: gm/,"
              + " packages: [maven] }\n",
          "contracts:\n  application: qits-x\n  golden-masters: { from: gm/, packages: [maven],"
              + " publish: if-changed }\n",
          "contracts:\n  application: qits-x\n  pacts:\n    publish: if-changed\n",
          "contracts:\n  application: qits-x\n  pacts:\n    qits-p-service: { packages: [maven],"
              + " publish: always }\n"
        }) {
      String message = refused(yaml).getMessage();
      assertTrue(message.contains("every contract package is if-changed by definition"), message);
    }
  }

  @Test
  public void pactsMustBeANonEmptyMappingKeyedByProvider() {
    assertTrue(
        refused("contracts:\n  application: qits-x\n  pacts: {}\n")
            .getMessage()
            .contains("non-empty mapping keyed by provider"));
    assertTrue(
        refused("contracts:\n  application: qits-x\n  pacts: [qits-projects]\n")
            .getMessage()
            .contains("non-empty mapping keyed by provider"));
    assertTrue(
        refused(
                "contracts:\n  application: qits-x\n  pacts:\n    Projects: { from: p/, packages:"
                    + " [maven] }\n")
            .getMessage()
            .contains("provider 'Projects'"));
  }

  @Test
  public void aPactProviderIsARepositoryNameAndFromIsGone() {
    String application =
        refused("contracts:\n  application: qits-x\n  pacts:\n    qits-projects: { packages: [maven] }\n")
            .getMessage();
    assertTrue(application.contains("provider 'qits-projects'"), application);
    assertTrue(application.contains("REPOSITORY name"), application);
    String from =
        refused(
                "contracts:\n  application: qits-x\n  pacts:\n    qits-projects-service: { from:"
                    + " pacts/, packages: [maven] }\n")
            .getMessage();
    assertTrue(from.contains("declares 'from'"), from);
    assertTrue(from.contains("<consumer repository>_<provider repository>.json"), from);
  }

  @Test
  public void fromIsARelativeDownwardPath() {
    assertTrue(
        refused(
                "contracts:\n  application: qits-x\n  golden-masters: { from: ../gm, packages:"
                    + " [maven] }\n")
            .getMessage()
            .contains("downwards"));
    assertTrue(
        refused("contracts:\n  application: qits-x\n  golden-masters: { packages: [maven] }\n")
            .getMessage()
            .contains("contracts.golden-masters.from is missing"));
  }

  // --- entities (qits-1945) ------------------------------------------------------------------------

  @Test
  public void entitiesIsAcceptedBesideGoldenMastersAndExposedOnTheRecord() {
    CiContracts accepted =
        contracts(
            """
            contracts:
              application: qits-x
              golden-masters: { from: golden-masters/, packages: [maven] }
              entities: docs/entities.json
            """);
    assertEquals("docs/entities.json", accepted.entities());

    CiContracts absent =
        contracts(
            """
            contracts:
              application: qits-x
              golden-masters: { from: golden-masters/, packages: [maven] }
            """);
    assertEquals(null, absent.entities());
  }

  @Test
  public void entitiesRequiresGoldenMasters() {
    String message =
        refused(
                "contracts:\n  application: qits-x\n  pacts:\n    qits-p-service: { packages:"
                    + " [maven] }\n  entities: docs/entities.json\n")
            .getMessage();
    assertTrue(message.contains("contracts.entities"), message);
    assertTrue(message.contains("declared without 'golden-masters'"), message);
  }

  @Test
  public void entitiesIsARelativeDownwardJsonPath() {
    assertTrue(
        refused(
                "contracts:\n  application: qits-x\n  golden-masters: { from: gm/, packages:"
                    + " [maven] }\n  entities: ../docs/entities.json\n")
            .getMessage()
            .contains("downwards"));
    assertTrue(
        refused(
                "contracts:\n  application: qits-x\n  golden-masters: { from: gm/, packages:"
                    + " [maven] }\n  entities: /docs/entities.json\n")
            .getMessage()
            .contains("downwards"));
    assertTrue(
        refused(
                "contracts:\n  application: qits-x\n  golden-masters: { from: gm/, packages:"
                    + " [maven] }\n  entities: ''\n")
            .getMessage()
            .contains("missing"));
    String notJson =
        refused(
                "contracts:\n  application: qits-x\n  golden-masters: { from: gm/, packages:"
                    + " [maven] }\n  entities: docs/entities.yaml\n")
            .getMessage();
    assertTrue(notJson.contains("must end in .json"), notJson);
  }

  // --- database (qits-2014) -------------------------------------------------------------------------

  @Test
  public void databaseIsAcceptedBesideGoldenMastersAndExposedOnTheRecord() {
    CiContracts withSlash =
        contracts(
            """
            contracts:
              application: qits-x
              golden-masters: { from: golden-masters/, packages: [maven] }
              database: docs/database/
            """);
    assertEquals("docs/database/", withSlash.database());

    CiContracts withoutSlash =
        contracts(
            """
            contracts:
              application: qits-x
              golden-masters: { from: golden-masters/, packages: [maven] }
              database: docs/database
            """);
    assertEquals("docs/database", withoutSlash.database());

    CiContracts absent =
        contracts(
            """
            contracts:
              application: qits-x
              golden-masters: { from: golden-masters/, packages: [maven] }
            """);
    assertEquals(null, absent.database());
  }

  @Test
  public void databaseRequiresGoldenMasters() {
    String message =
        refused(
                "contracts:\n  application: qits-x\n  pacts:\n    qits-p-service: { packages:"
                    + " [maven] }\n  database: docs/database/\n")
            .getMessage();
    assertTrue(message.contains("contracts.database"), message);
    assertTrue(message.contains("declared without 'golden-masters'"), message);
  }

  @Test
  public void databaseIsARelativeDownwardPath() {
    assertTrue(
        refused(
                "contracts:\n  application: qits-x\n  golden-masters: { from: gm/, packages:"
                    + " [maven] }\n  database: ../docs/database/\n")
            .getMessage()
            .contains("downwards"));
    assertTrue(
        refused(
                "contracts:\n  application: qits-x\n  golden-masters: { from: gm/, packages:"
                    + " [maven] }\n  database: /docs/database/\n")
            .getMessage()
            .contains("downwards"));
    assertTrue(
        refused(
                "contracts:\n  application: qits-x\n  golden-masters: { from: gm/, packages:"
                    + " [maven] }\n  database: ''\n")
            .getMessage()
            .contains("missing"));
  }

  // --- routes (qits-1948) --------------------------------------------------------------------------

  @Test
  public void routesIsAcceptedAndExposedOnTheRecord() {
    CiContracts accepted =
        contracts(
            """
            contracts:
              application: qits-landing
              routes: { from: src/testing/browser/freezes }
              pacts:
                qits-projects-service: { packages: [maven] }
            """);
    assertEquals("src/testing/browser/freezes", accepted.routesFrom());
    assertEquals(
        List.of("eu.wohlben.qits:qits-landing-app-pacts-qits-projects-service"),
        accepted.packages("qits-landing-app").stream().map(Package::name).toList(),
        "routes names no package: it is a docs site, not an announced artifact");

    CiContracts alone =
        contracts(
            """
            contracts:
              application: qits-landing
              routes: { from: freezes/ }
            """);
    assertEquals("freezes/", alone.routesFrom(), "routes alone is a tree worth the section");
    assertTrue(alone.packages("qits-landing-app").isEmpty());

    CiContracts absent =
        contracts(
            """
            contracts:
              application: qits-x
              golden-masters: { from: golden-masters/, packages: [maven] }
            """);
    assertEquals(null, absent.routesFrom());
  }

  @Test
  public void routesRequiresTheApplication() {
    String message =
        refused("contracts:\n  routes: { from: freezes/ }\n").getMessage();
    assertTrue(message.contains("contracts.application is missing"), message);
  }

  @Test
  public void routesIsAMappingOfFromAndNothingElse() {
    String notAMapping =
        refused("contracts:\n  application: qits-x\n  routes: freezes/\n").getMessage();
    assertTrue(notAMapping.contains("contracts.routes must be a mapping of { from }"), notAMapping);
    String unknown =
        refused("contracts:\n  application: qits-x\n  routes: { from: freezes/, packages: [npm] }\n")
            .getMessage();
    assertTrue(unknown.contains("contracts.routes declares an unknown key 'packages'"), unknown);
    assertTrue(unknown.contains("it declares only 'from'"), unknown);
    String publish =
        refused("contracts:\n  application: qits-x\n  routes: { from: freezes/, publish: always }\n")
            .getMessage();
    assertTrue(publish.contains("every contract package is if-changed by definition"), publish);
    String vocabulary =
        refused("contracts:\n  application: qits-x\n  route: { from: freezes/ }\n").getMessage();
    assertTrue(
        vocabulary.contains(
            "'application', 'golden-masters', 'entities', 'database', 'routes', 'pacts', 'mirror'"
                + " and 'provider'"),
        vocabulary);
  }

  @Test
  public void routesFromIsANonEmptyRelativeDownwardPath() {
    for (String from : new String[] {"/abs/freezes", "../freezes", "a/../../b", "a/.."}) {
      String message =
          refused("contracts:\n  application: qits-x\n  routes: { from: '" + from + "' }\n")
              .getMessage();
      assertTrue(message.contains("contracts.routes.from"), message);
      assertTrue(message.contains("downwards"), message);
    }
    for (String yaml :
        new String[] {
          "contracts:\n  application: qits-x\n  routes: {}\n",
          "contracts:\n  application: qits-x\n  routes: { from: '' }\n"
        }) {
      String message = refused(yaml).getMessage();
      assertTrue(message.contains("contracts.routes.from is missing"), message);
    }
  }

  // --- provider (qits-3172) ------------------------------------------------------------------------

  @Test
  public void providerNamesTheRepositoryTheConsumersPactAgainst() {
    CiContracts declared =
        contracts(
            "contracts:\n  application: qits-githost\n  provider: qits-githost-service\n"
                + "  golden-masters: { from: golden-masters/, packages: [maven, npm] }\n"
                + "  pacts:\n    qits-idp-service: { packages: [maven] }\n");
    assertEquals("qits-githost-service", declared.provider());
    assertEquals(
        List.of(
            "eu.wohlben.qits:qits-githost-golden-masters",
            "@qits/githost-golden-masters",
            "eu.wohlben.qits:qits-githost-goservice-pacts-qits-idp-service"),
        declared.packages("qits-githost-goservice").stream().map(Package::name).toList(),
        "the key moves no coordinate: own pacts keep this repository's name");
    assertEquals(
        null,
        contracts("contracts:\n  application: qits-x\n  golden-masters: { from: g/, packages: [maven] }\n")
            .provider(),
        "without the key nothing is declared");
  }

  @Test
  public void providerIsARepositoryNameEndingInItsRole() {
    for (String value : new String[] {"qits-githost", "'Qits-x-service'", "[qits-x-service]", "''"}) {
      String message =
          refused(
                  "contracts:\n  application: qits-x\n  provider: "
                      + value
                      + "\n  golden-masters: { from: g/, packages: [maven] }\n")
              .getMessage();
      assertTrue(message.contains("contracts.provider is"), message);
      assertTrue(message.contains("ending in its role"), message);
    }
  }

  // --- mirror (qits-2465) --------------------------------------------------------------------------

  private static final String PACTS =
      """
      contracts:
        application: qits-landing
        pacts:
          qits-projects-service: { packages: [maven] }
      """;

  @Test
  public void mirrorIsAcceptedAndExposedOnTheRecord() {
    CiContracts accepted =
        contracts(
            PACTS
                + """
                  mirror:
                    repository: qits-platform-access-monorepo
                    framework: pact-js
                    excluded:
                      qits-system-service: "the CLI has no system verbs"
                      qits-workspaces-service:
                        getAgentActiveProcess: "a live terminal view"
                """);
    CiContracts.Mirror mirror = accepted.mirror();
    assertEquals("qits-platform-access-monorepo", mirror.repository());
    assertEquals("pact-js", mirror.framework());
    assertEquals("the CLI has no system verbs", mirror.excluded().get("qits-system-service").reason());
    assertEquals(
        Map.of("getAgentActiveProcess", "a live terminal view"),
        mirror.excluded().get("qits-workspaces-service").operations());
    assertTrue(mirror.excludes("qits-system-service", "anything"), "a string excludes the provider");
    assertTrue(mirror.excludes("qits-workspaces-service", "getAgentActiveProcess"));
    assertFalse(mirror.excludes("qits-workspaces-service", "listWorkspaces"));
    assertFalse(mirror.excludes("qits-projects-service", "listProjects"));
    assertEquals(
        List.of("eu.wohlben.qits:qits-landing-app-pacts-qits-projects-service"),
        accepted.packages("qits-landing-app").stream().map(Package::name).toList(),
        "a mirror names no package");

    CiContracts bare =
        contracts(PACTS + "  mirror: { repository: qits-platform-access-monorepo }\n");
    assertEquals(null, bare.mirror().framework(), "the framework is the check's to demand");
    assertTrue(bare.mirror().excluded().isEmpty());
    assertEquals(null, contracts(PACTS).mirror(), "without the key nothing is mirrored");
  }

  @Test
  public void anUnknownFrameworkIsNotAParseError() {
    // A parse error records no run at all; the check names the supported frameworks in a red QA run.
    assertEquals(
        "pact-python",
        contracts(PACTS + "  mirror: { repository: qits-x-app, framework: pact-python }\n")
            .mirror()
            .framework());
  }

  @Test
  public void aBlankExclusionReasonIsRefused() {
    for (String excluded :
        List.of(
            "      qits-system-service: \"\"\n",
            "      qits-system-service: \"  \"\n",
            "      qits-system-service:\n",
            "      qits-workspaces-service:\n        getAgentActiveProcess: \"\"\n",
            "      qits-workspaces-service:\n        getAgentActiveProcess:\n")) {
      String message =
          refused(PACTS + "  mirror:\n    repository: qits-x-app\n    excluded:\n" + excluded)
              .getMessage();
      assertTrue(message.startsWith(PATH), message);
      assertTrue(message.contains("must be the reason it is excluded"), message);
    }
  }

  @Test
  public void mirrorNeedsARepositoryAndKnowsOnlyItsKeys() {
    String missing = refused(PACTS + "  mirror: { framework: pact-js }\n").getMessage();
    assertTrue(missing.contains("contracts.mirror.repository is missing"), missing);
    String malformed = refused(PACTS + "  mirror: { repository: Qits_X }\n").getMessage();
    assertTrue(malformed.contains("'Qits_X'"), malformed);
    String unknown =
        refused(PACTS + "  mirror: { repository: qits-x-app, frameworks: pact-js }\n")
            .getMessage();
    assertTrue(unknown.contains("unknown key 'frameworks'"), unknown);
    String empty =
        refused(
                PACTS
                    + "  mirror:\n    repository: qits-x-app\n    excluded:\n"
                    + "      qits-system-service: {}\n")
            .getMessage();
    assertTrue(empty.contains("excludes no operation"), empty);
    String notAMap = refused(PACTS + "  mirror: qits-x-app\n").getMessage();
    assertTrue(notAMap.contains("must be a mapping of { repository, framework, excluded }"), notAMap);
  }
}
