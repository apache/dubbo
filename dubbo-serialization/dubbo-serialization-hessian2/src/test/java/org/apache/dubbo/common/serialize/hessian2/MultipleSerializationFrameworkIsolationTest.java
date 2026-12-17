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
package org.apache.dubbo.common.serialize.hessian2;

import org.apache.dubbo.common.URL;
import org.apache.dubbo.common.serialize.DefaultMultipleSerialization;
import org.apache.dubbo.common.utils.SerializeSecurityManager;
import org.apache.dubbo.rpc.model.FrameworkModel;
import org.apache.dubbo.serialization.isolation.IsolatedPojo;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

/**
 * The serialization allow list belongs to a {@link FrameworkModel}. A call must be checked against the framework
 * of its own URL, not against the default framework.
 */
class MultipleSerializationFrameworkIsolationTest {
    private static final String SERIALIZATION = "hessian2";

    private FrameworkModel other;
    private FrameworkModel allowing;
    private URL allowingUrl;
    private URL otherUrl;

    @BeforeEach
    void setUp() {
        other = new FrameworkModel();
        // Pin the default framework before `allowing` exists, so `allowing` is never the default one.
        FrameworkModel.defaultModel();
        allowing = new FrameworkModel();
        allowing.getBeanFactory().getBean(SerializeSecurityManager.class).addToAllowed(IsolatedPojo.class.getName());
        allowingUrl = URL.valueOf("tri://localhost:50051/test", allowing.newApplication());
        otherUrl = URL.valueOf("tri://localhost:50051/test", other.newApplication());
    }

    @AfterEach
    void tearDown() {
        allowing.destroy();
        other.destroy();
    }

    @Test
    void usesTheAllowListOfTheUrlFrameworkWhenSerializing() throws Exception {
        IsolatedPojo pojo = new IsolatedPojo("value");
        ByteArrayOutputStream out = new ByteArrayOutputStream();

        new DefaultMultipleSerialization().serialize(allowingUrl, SERIALIZATION, IsolatedPojo.class, pojo, out);

        assertEquals(
                pojo,
                new DefaultMultipleSerialization()
                        .deserialize(
                                allowingUrl,
                                SERIALIZATION,
                                IsolatedPojo.class,
                                new ByteArrayInputStream(out.toByteArray())));
    }

    @Test
    void rejectsAClassThatOnlyAnotherFrameworkAllows() {
        assertThrows(Exception.class, () -> new DefaultMultipleSerialization()
                .serialize(
                        otherUrl,
                        SERIALIZATION,
                        IsolatedPojo.class,
                        new IsolatedPojo("value"),
                        new ByteArrayOutputStream()));
    }
}
