package handbook.ex25_pipeline;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import java.util.HashSet;
import org.junit.jupiter.api.Test;

class WorkloadTest {
  @Test
  void oneInTenEventsDuplicatesAnEarlierId() {
    var load = new Workload(1_000);
    var ids = new HashSet<Long>();
    for (long i = 0; i < load.events(); i++) {
      ids.add(load.eventAt(i).id());
    }
    assertEquals(load.distinct(), ids.size());
    assertEquals(900, load.distinct());
    assertEquals(4, load.idOf(9));
    assertEquals(11, load.idOf(11));
  }

  @Test
  void duplicateHasTheTypeOfItsFirstOccurrence() {
    var load = new Workload(100);
    assertEquals(load.eventAt(4), load.eventAt(9));
  }

  @Test
  void sequentialCountsAddUpToTheDistinctIds() {
    var load = new Workload(1_000);
    long total = 0;
    for (long c : load.sequentialCounts()) {
      total += c;
    }
    assertEquals(load.distinct(), total);
  }

  @Test
  void negativeEventCountIsRejected() {
    assertThrows(IllegalArgumentException.class, () -> new Workload(-1));
  }
}
