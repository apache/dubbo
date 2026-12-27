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
package org.apache.dubbo.common.serialize;

import org.apache.dubbo.common.URL;
import org.apache.dubbo.rpc.model.FrameworkModel;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.util.concurrent.atomic.AtomicReference;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertSame;
import static org.mockito.Mockito.mock;

/**
 * The codec resolves its security and creator state from the framework of the URL it receives. The URL of the call
 * must reach the codec, otherwise a call in one {@link FrameworkModel} is checked against another one.
 */
class DefaultMultipleSerializationTest {
    private static final AtomicReference<URL> SERIALIZE_URL = new AtomicReference<>();
    private static final AtomicReference<URL> DESERIALIZE_URL = new AtomicReference<>();

    private FrameworkModel framework;
    private URL url;

    @BeforeEach
    void setUp() {
        SERIALIZE_URL.set(null);
        DESERIALIZE_URL.set(null);
        framework = new FrameworkModel();
        framework.getExtensionLoader(Serialization.class).addExtension("urlRecording", UrlRecordingSerialization.class);
        url = URL.valueOf("tri://localhost:50051/test", framework.newApplication());
    }

    @AfterEach
    void tearDown() {
        framework.destroy();
    }

    @Test
    void serializePassesTheCallUrlToTheSerialization() throws IOException {
        new DefaultMultipleSerialization()
                .serialize(url, "urlRecording", String.class, "value", new ByteArrayOutputStream());

        assertSame(url, SERIALIZE_URL.get());
    }

    @Test
    void deserializePassesTheCallUrlToTheSerialization() throws IOException, ClassNotFoundException {
        new DefaultMultipleSerialization()
                .deserialize(url, "urlRecording", String.class, new ByteArrayInputStream(new byte[0]));

        assertSame(url, DESERIALIZE_URL.get());
    }

    public static class UrlRecordingSerialization implements Serialization {
        @Override
        public byte getContentTypeId() {
            return 125;
        }

        @Override
        public String getContentType() {
            return "x-application/url-recording";
        }

        @Override
        public ObjectOutput serialize(URL url, OutputStream output) {
            SERIALIZE_URL.set(url);
            return mock(ObjectOutput.class);
        }

        @Override
        public ObjectInput deserialize(URL url, InputStream input) {
            DESERIALIZE_URL.set(url);
            return mock(ObjectInput.class);
        }
    }
}
