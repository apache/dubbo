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

package org.apache.dubbo.rpc.protocol.tri.rest.util

import spock.lang.Specification

class RestUtilsTest extends Specification {

    def "replace placeholder"() {
        given:
            def properties = [name: 'cat', v: '2', 'api.prefix': '/api']
        expect:
            RestUtils.replacePlaceholder(text, { properties[it] }) == result
        where:
            text                               | result
            null                               | null
            '/plain'                           | '/plain'
            '/${name}/a'                       | '/cat/a'
            '/$name'                           | '/cat'
            '/${none}/a'                       | '/${none}/a'
            '/${none:dog}/a'                   | '/dog/a'
            '/${name:dog}/a'                   | '/cat/a'
            '/$$name'                          | '/$name'
            '/{id:\\d+$}/${name}'              | '/{id:\\d+$}/cat'
            // single character name
            '/${v}/a'                          | '/2/a'
            '/$v'                              | '/2'
            // single character default value
            '/${none:1}/a'                     | '/1/a'
            '/${v:1}/a'                        | '/2/a'
            // empty default value
            '${none:}/a'                       | '/a'
            '${api.prefix:}/a'                 | '/api/a'
            // default value containing colons
            '${none:http://localhost:8080}/a'  | 'http://localhost:8080/a'
            '${none::}/a'                      | ':/a'
            '${api.prefix:http://localhost}/a' | '/api/a'
    }
}
