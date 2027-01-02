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

package org.apache.dubbo.rpc.protocol.tri.rest.support.basic

import org.apache.dubbo.remoting.http12.rest.Mapping
import org.apache.dubbo.rpc.protocol.tri.rest.test.BaseServiceTest
import org.apache.dubbo.rpc.protocol.tri.test.TestRequest
import org.apache.dubbo.rpc.protocol.tri.test.TestRunnerBuilder

import groovy.transform.CompileStatic

class RestProducesTest extends BaseServiceTest {

    @Override
    void setupService(TestRunnerBuilder builder) {
        builder.provider(new ProducesServiceImpl())
    }

    def "select the method by accept header"() {
        given:
            def request = new TestRequest(
                path: path,
                accept: accept
            )
        expect:
            runner.get(request) == output
        where:
            path           | accept                                                            | output
            '/jsonOrHtml'  | 'application/json, text/plain, */*'                               | 'json'
            '/jsonOrHtml'  | 'text/html,application/xhtml+xml,application/xml;q=0.9,*/*;q=0.8' | 'html'
            '/jsonOrHtml'  | 'application/json;q=0.5, text/html'                               | 'html'
            '/jsonOrHtml'  | 'text/*, application/json;q=0.5'                                  | 'html'
            '/jsonOrOther' | 'application/json'                                                | 'json'
            '/jsonOrOther' | '*/*'                                                             | 'other'
    }

    @Mapping('/')
    @CompileStatic
    interface ProducesService {

        @Mapping(path = '/jsonOrHtml', produces = 'application/json')
        String json()

        @Mapping(path = '/jsonOrHtml', produces = 'text/html')
        String html()

        @Mapping(path = '/jsonOrOther', produces = 'application/json')
        String jsonFirst()

        @Mapping(path = '/jsonOrOther')
        String other()
    }

    @CompileStatic
    static class ProducesServiceImpl implements ProducesService {

        @Override
        String json() {
            return 'json'
        }

        @Override
        String html() {
            return 'html'
        }

        @Override
        String jsonFirst() {
            return 'json'
        }

        @Override
        String other() {
            return 'other'
        }
    }

}
