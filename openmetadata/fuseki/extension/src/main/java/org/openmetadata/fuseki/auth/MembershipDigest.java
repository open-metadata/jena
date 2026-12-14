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

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.Collection;
import java.util.HexFormat;
import java.util.Locale;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

/**
 * The digest OpenMetadata sends in {@code OWNER_IN_TEAM}: lowercase hex SHA-256 of the distinct,
 * lowercased, sorted member user ids joined by a newline. OpenMetadata's {@code MembershipDigest}
 * computes the same value; both pin one shared test vector.
 */
public final class MembershipDigest {
  private static final Pattern FORM = Pattern.compile("[0-9a-f]{64}");

  private MembershipDigest() {}

  /** Whether {@code value} has the form {@link #of} produces: 64 lowercase hex digits. */
  public static boolean isDigest(final String value) {
    return value != null && FORM.matcher(value).matches();
  }

  public static String of(final Collection<String> userIds) {
    final String canonical =
        userIds.stream()
            .map(id -> id.toLowerCase(Locale.ROOT))
            .distinct()
            .sorted()
            .collect(Collectors.joining("\n"));
    return HexFormat.of().formatHex(sha256().digest(canonical.getBytes(StandardCharsets.UTF_8)));
  }

  private static MessageDigest sha256() {
    try {
      return MessageDigest.getInstance("SHA-256");
    } catch (NoSuchAlgorithmException exception) {
      throw new IllegalStateException("SHA-256 is required by every Java platform", exception);
    }
  }
}
