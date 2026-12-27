package handbook.ex25_pipeline;

import java.util.HashSet;

/**
 * A reproducible stream of events in which one in ten is a duplicate. Every event is a pure
 * function of its index, so any number of producer threads can generate their share without sharing
 * a counter or a random generator.
 *
 * <p>Index {@code i} is a duplicate when {@code i % 10 == 9}: it repeats the id of index {@code i -
 * 5}, which is a first occurrence. Duplicates may therefore reach the pipeline before or after the
 * event they repeat; the pipeline must accept the id exactly once either way.
 *
 * @param events how many events the stream holds, at least zero
 */
public record Workload(long events) {
  /** The number of event types; an event's type is its id modulo this. */
  public static final int TYPES = 4;

  /**
   * Creates a workload.
   *
   * @throws IllegalArgumentException if {@code events} is negative
   */
  public Workload {
    if (events < 0) {
      throw new IllegalArgumentException("events must not be negative: " + events);
    }
  }

  /**
   * Returns the id of the event at an index: the index itself, or the id five places earlier when
   * the index ends in 9.
   *
   * @param index the event's position, from 0
   * @return the event id
   */
  public long idOf(long index) {
    return index % 10 == 9 ? index - 5 : index;
  }

  /**
   * Returns the event at an index. A duplicate carries the same type as its first occurrence.
   *
   * @param index the event's position, from 0
   * @return the event
   */
  public EventPipeline.Event eventAt(long index) {
    long id = idOf(index);
    return new EventPipeline.Event(id, (int) (id % TYPES));
  }

  /**
   * Returns how many distinct ids the stream holds.
   *
   * @return the event count minus the duplicates
   */
  public long distinct() {
    return events - events / 10;
  }

  /**
   * Runs the stream through a plain {@link HashSet} on one thread and counts first occurrences by
   * type. This is the reference answer the concurrent pipeline is compared with.
   *
   * @return the number of accepted events per type, indexed by type
   */
  public long[] sequentialCounts() {
    var seen = new HashSet<Long>();
    long[] counts = new long[TYPES];
    for (long i = 0; i < events; i++) {
      var event = eventAt(i);
      if (seen.add(event.id())) {
        counts[event.type()]++;
      }
    }
    return counts;
  }
}
