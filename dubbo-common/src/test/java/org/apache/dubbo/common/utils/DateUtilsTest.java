/*
 * Licensed to the Apache Software Foundation (ASF) under one or more
 * contributor license agreements.  See the NOTICE file distributed with
 * this work for additional information regarding copyright ownership.
 * The ASF licenses this file to You under the Apache License, Version 2.0
 * (the "License"); you may not use this file except in compliance with
 * the License.  You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */
package org.apache.dubbo.common.utils;

import java.time.Instant;
import java.time.OffsetDateTime;
import java.util.Date;
import java.util.TimeZone;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

class DateUtilsTest {

    @ParameterizedTest
    @CsvSource({
        "UTC, 2025-01-09, 2025-01-09T00:00:00Z",
        "UTC, 2025-01-09 12:34, 2025-01-09T12:34:00Z",
        "UTC, Thu Jan 9 12:34:56 2025, 2025-01-09T12:34:56Z",
        "UTC, Fri Jan 10 12:34:56 2025, 2025-01-10T12:34:56Z",
        "UTC, 'Thu, 09-Jan-25 12:34:56 GMT', 2025-01-09T12:34:56Z",
        "America/New_York, 2024-07-15 12:00:00, 2024-07-15T16:00:00Z",
        "America/New_York, 2024-01-15 12:00:00, 2024-01-15T17:00:00Z",
        "Europe/Berlin, 2024-07-15 12:00:00, 2024-07-15T10:00:00Z",
        "Europe/Berlin, 2024-01-15 12:00:00, 2024-01-15T11:00:00Z",
        "Asia/Kolkata, 2024-07-15 12:00:00, 2024-07-15T06:30:00Z",
        "UTC, 2024-07-15 12:00:00, 2024-07-15T12:00:00Z"
    })
    void parseRecognizesDateFormatsInTimeZone(String zone, String input, String expected) {
        TimeZone original = TimeZone.getDefault();
        try {
            TimeZone.setDefault(TimeZone.getTimeZone(zone));
            assertEquals(Date.from(Instant.parse(expected)), DateUtils.parse(input));
        } finally {
            TimeZone.setDefault(original);
        }
    }

    @ParameterizedTest
    @CsvSource({
        "2024-07-15T12:00:00+05:30, 2024-07-15T06:30:00Z",
        "2024-07-15T12:00:00-04:00, 2024-07-15T16:00:00Z",
        "2024-07-15T12:00:00Z, 2024-07-15T12:00:00Z"
    })
    void toDateHonorsAnExplicitOffset(String timestamp, String expected) {
        assertEquals(Date.from(Instant.parse(expected)), DateUtils.toDate(OffsetDateTime.parse(timestamp)));
    }

    @ParameterizedTest
    @CsvSource({"-1", "-1000000000", "-315619200000", "0", "1736426096000"})
    void parseAcceptsEpochMillisOnEitherSideOfTheEpoch(long millis) {
        assertEquals(new Date(millis), DateUtils.parse(Long.toString(millis)));
    }

    @ParameterizedTest
    @CsvSource({"-", "--1", "1-2"})
    void parseRejectsMalformedEpochMillis(String input) {
        assertThrows(IllegalArgumentException.class, () -> DateUtils.parse(input));
    }

    @ParameterizedTest
    @CsvSource({"2025-01-09T12:34:56.123Z", "2025-01-09T12:34:56.123000Z", "2025-01-09T12:34:56.123000000Z"})
    void parsePreservesIsoFractionalSeconds(String timestamp) {
        assertEquals(Instant.parse(timestamp), DateUtils.parse(timestamp).toInstant());
    }

    @ParameterizedTest
    @CsvSource({"2025-01-09T12:34:56Z", "2025-01-10T12:34:56Z"})
    void parseRoundTripsHeaderDates(String timestamp) {
        Date date = Date.from(Instant.parse(timestamp));
        assertEquals(date, DateUtils.parse(DateUtils.formatHeader(date)));
    }

    @Test
    void parseStillAcceptsJdkDateStrings() {
        String input = "Thu Jan 09 12:34:56 GMT 2025";
        assertEquals(DateUtils.parse(input, DateUtils.JDK_TIME_FORMAT), DateUtils.parse(input));
    }

    @Test
    void parseRejectsInvalidLocalTimestamp() {
        assertThrows(IllegalArgumentException.class, () -> DateUtils.parse("2024-13-15 12:00:00"));
    }
}
