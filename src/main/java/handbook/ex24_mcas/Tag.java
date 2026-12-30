package handbook.ex24_mcas;

/**
 * A value with identity, for the demo and the scripted schedules. Two tags with the same name are
 * different objects, so a cell that holds one will not match the other.
 */
final class Tag {
  private final String name;

  /**
   * Creates a tag.
   *
   * @param name the text {@code toString} returns
   */
  Tag(String name) {
    this.name = name;
  }

  @Override
  public String toString() {
    return name;
  }
}
