// SPDX-License-Identifier: Apache-2.0
package com.modcron.nodes.airtable;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import org.junit.jupiter.api.Test;

/** The licence and the notice travel in the jar, and the notice names what is bundled. */
class LicenceTest {

  private static String read(String name) throws IOException {
    // this module's own classes directory: other jars on the test classpath have their own copies
    var here = java.nio.file.Path.of(LicenceTest.class.getProtectionDomain().getCodeSource().getLocation().getPath());
    var main = here.resolveSibling("classes").resolve(name.substring(1));
    assertThat(main).as(name).exists();
    return java.nio.file.Files.readString(main, StandardCharsets.UTF_8);
  }

  @Test
  void theLicenceAndTheNoticeAreInTheJarAndNameTheBundledKit() throws IOException {
    assertThat(read("/META-INF/LICENSE")).contains("Apache License").contains("Version 2.0");
    assertThat(read("/META-INF/NOTICE"))
        .contains("Luumo Factory Limited")
        .contains("Modcron plugin kit")
        .contains("Apache License 2.0");
  }
}
