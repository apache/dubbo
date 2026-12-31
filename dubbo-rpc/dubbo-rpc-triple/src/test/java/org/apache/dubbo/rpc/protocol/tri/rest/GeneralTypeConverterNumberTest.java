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
package org.apache.dubbo.rpc.protocol.tri.rest;

import org.apache.dubbo.rpc.model.FrameworkModel;
import org.apache.dubbo.rpc.protocol.tri.rest.argument.GeneralTypeConverter;

import java.math.BigDecimal;
import java.math.BigInteger;
import java.util.concurrent.atomic.AtomicLong;

import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.Test;

class GeneralTypeConverterNumberTest {
    @Test
    void preservesLargeIntegralValuesWhenConvertingToBigDecimal() {
        GeneralTypeConverter converter = new GeneralTypeConverter(FrameworkModel.defaultModel());
        long value = (1L << 53) + 1;
        BigInteger large = BigInteger.ONE.shiftLeft(80).add(BigInteger.ONE);
        Assertions.assertEquals(BigDecimal.valueOf(value), converter.convert(value, BigDecimal.class));
        Assertions.assertEquals(
                BigDecimal.valueOf(-value), converter.convert(new AtomicLong(-value), BigDecimal.class));
        Assertions.assertEquals(new BigDecimal(large), converter.convert(large, BigDecimal.class));
        Assertions.assertEquals(BigDecimal.valueOf(1.25), converter.convert(1.25, BigDecimal.class));
    }

    @Test
    void keepsLongValueSemanticsForOtherBigIntegerSources() {
        GeneralTypeConverter converter = new GeneralTypeConverter(FrameworkModel.defaultModel());
        Assertions.assertEquals(
                BigInteger.valueOf(Long.MAX_VALUE), converter.convert(Long.MAX_VALUE, BigInteger.class));
        Assertions.assertEquals(BigInteger.valueOf(-1), converter.convert(-1.75, BigInteger.class));
    }

    @Test
    void truncatesOnlyTheFractionWhenConvertingBigDecimalToBigInteger() {
        GeneralTypeConverter converter = new GeneralTypeConverter(FrameworkModel.defaultModel());
        BigDecimal value = new BigDecimal("18446744073709551617.75");
        Assertions.assertEquals(value.toBigInteger(), converter.convert(value, BigInteger.class));
        Assertions.assertEquals(value.negate().toBigInteger(), converter.convert(value.negate(), BigInteger.class));
    }
}
