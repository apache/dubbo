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
package org.apache.dubbo.rpc.protocol.tri.rest.support.spring;

import java.lang.reflect.Constructor;

import org.springframework.web.context.request.ServletWebRequest;

// Spring 5 uses javax.servlet and Spring 6 uses jakarta.servlet. Both can be
// on the classpath, so use the types declared by the loaded Spring classes.
final class ServletApi {
    static final Class<?> REQUEST;
    static final Class<?> RESPONSE;
    static final Constructor<ServletWebRequest> WEB_REQUEST;

    static {
        try {
            REQUEST = ServletWebRequest.class.getMethod("getRequest").getReturnType();
            RESPONSE = ServletWebRequest.class.getMethod("getResponse").getReturnType();
            WEB_REQUEST = ServletWebRequest.class.getConstructor(REQUEST);
        } catch (NoSuchMethodException e) {
            throw new IllegalStateException(e);
        }
    }

    private ServletApi() {}
}
