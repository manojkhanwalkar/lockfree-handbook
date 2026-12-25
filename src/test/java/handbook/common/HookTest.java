package handbook.common;

import static org.junit.jupiter.api.Assertions.assertEquals;

import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Test;

class HookTest {
  @Test
  void noneDoesNothingAndCustomHooksSeeThePointName() {
    Hook.NONE.at("anything");
    List<String> seen = new ArrayList<>();
    Hook recording = seen::add;
    recording.at("enq.afterLink");
    assertEquals(List.of("enq.afterLink"), seen);
  }
}
