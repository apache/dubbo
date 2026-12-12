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

import java.util.Date;
import java.util.TimeZone;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;

class DateUtilsTest {

    private final TimeZone originalTimeZone = TimeZone.getDefault();

    @AfterEach
    void restoreTimeZone() {
        TimeZone.setDefault(originalTimeZone);
    }

    @Test
    void shouldRoundTripLocalDateTimeDuringDaylightSavingTime() {
        TimeZone.setDefault(TimeZone.getTimeZone("America/New_York"));
        String value = "2024-07-15 12:00:00";

        assertEquals(value, DateUtils.format(DateUtils.parse(value)));
    }

    @Test
    void shouldRoundTripLocalDateTimeInSouthernHemisphereDaylightSavingTime() {
        TimeZone.setDefault(TimeZone.getTimeZone("Australia/Lord_Howe"));
        String value = "2024-01-15 12:00:00";

        assertEquals(value, DateUtils.format(DateUtils.parse(value)));
    }

    @Test
    void shouldKeepExplicitOffsetParsingIndependentOfDefaultZone() {
        TimeZone.setDefault(TimeZone.getTimeZone("America/New_York"));

        Date date = DateUtils.parse("2024-07-15T12:00:00+02:00");

        assertEquals("2024-07-15 10:00:00", DateUtils.formatUTC(date, DateUtils.DATE_TIME_FORMAT));
    }
}
