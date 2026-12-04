package eu.wohlben.qits.ci.control;

/**
 * {@code pact-go}'s pact files, as a Go consumer's pact tests write them through the official
 * pact-go v2 (epic qits-3101): pact v4, the operation on each interaction's {@code qits-call}
 * reference. See {@link PactParityAdapter}.
 */
public final class PactGoParityAdapter implements PactParityAdapter {

  static final String FRAMEWORK = "pact-go";

  @Override
  public String framework() {
    return FRAMEWORK;
  }

  @Override
  public PactFile read(String path, String content) {
    return PactParityAdapter.readPactV4(path, content);
  }
}
