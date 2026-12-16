/*
 *  Copyright 2026 Collate
 *  Licensed under the Apache License, Version 2.0 (the "License");
 *  you may not use this file except in compliance with the License.
 *  You may obtain a copy of the License at
 *  http://www.apache.org/licenses/LICENSE-2.0
 *  Unless required by applicable law or agreed to in writing, software
 *  distributed under the License is distributed on an "AS IS" BASIS,
 *  WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 *  See the License for the specific language governing permissions and
 *  limitations under the License.
 */
package org.openmetadata.fuseki.auth;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;

import java.util.List;
import org.junit.jupiter.api.Test;

class MembershipDigestTest {
  /** OpenMetadata's {@code MembershipDigestTest} pins the same vector. */
  @Test
  void matchesTheVectorSharedWithOpenMetadata() {
    assertEquals(
        "7a70c782c5d30f61a8f57b905eaa11c41ec8ffeafaa3a0e99c4fca60044a28d4",
        MembershipDigest.of(
            List.of(
                "00000000-0000-0000-0000-000000000002", "00000000-0000-0000-0000-000000000001")));
  }

  @Test
  void ignoresOrderCaseAndDuplicates() {
    final String lower =
        MembershipDigest.of(
            List.of("aaaaaaaa-0000-0000-0000-000000000001", "bbbbbbbb-0000-0000-0000-000000000002"));
    assertEquals(
        lower,
        MembershipDigest.of(
            List.of(
                "BBBBBBBB-0000-0000-0000-000000000002",
                "aaaaaaaa-0000-0000-0000-000000000001",
                "aaaaaaaa-0000-0000-0000-000000000001")));
    assertNotEquals(lower, MembershipDigest.of(List.of("aaaaaaaa-0000-0000-0000-000000000001")));
  }

  @Test
  void digestsTheEmptySetAsTheEmptyString() {
    assertEquals(
        "e3b0c44298fc1c149afbf4c8996fb92427ae41e4649b934ca495991b7852b855",
        MembershipDigest.of(List.of()));
  }
}
