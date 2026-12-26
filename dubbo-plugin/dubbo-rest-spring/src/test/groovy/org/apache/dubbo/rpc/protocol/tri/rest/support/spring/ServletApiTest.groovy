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

package org.apache.dubbo.rpc.protocol.tri.rest.support.spring

import org.apache.dubbo.remoting.http12.HttpHeaders
import org.apache.dubbo.remoting.http12.h1.Http1RequestMetadata
import org.apache.dubbo.rpc.Result
import org.apache.dubbo.rpc.protocol.tri.rest.RestConstants
import org.apache.dubbo.rpc.protocol.tri.rest.filter.RestFilter
import org.apache.dubbo.rpc.protocol.tri.rest.mapping.meta.ParameterMeta

import org.springframework.core.SpringVersion
import org.springframework.web.context.request.NativeWebRequest
import org.springframework.web.context.request.WebRequest
import org.springframework.web.servlet.HandlerInterceptor
import spock.lang.Specification

class ServletApiTest extends Specification {
    private static final String SERVLET = 'org.apache.dubbo.rpc.protocol.tri.rest.support.servlet.' +
            (SpringVersion.version.startsWith('5.') ? '' : 'jakarta.')

    def metadata = new Http1RequestMetadata(HttpHeaders.create(), 'GET', '/test')
    def request = Class.forName(SERVLET + 'ServletHttpRequestAdapter').newInstance(metadata, null, null, null)
    def response = Class.forName(SERVLET + 'ServletHttpResponseAdapter').newInstance()
    def interceptor = Mock(HandlerInterceptor)
    def filter = new HandlerInterceptorAdapter().adapt(interceptor)
    def chain = Mock(RestFilter.FilterChain)

    def "wraps the servlet request for #target.simpleName"() {
        given:
            def parameter = Stub(ParameterMeta) { getType() >> target }
        expect:
            new SpringMiscArgumentResolver().resolve(parameter, request, response).nativeRequest.is(request)
        where:
            target << [WebRequest, NativeWebRequest]
    }

    def "passes the original request, result and exception to Spring MVC"() {
        given:
            def handler = new Object()
            request.setAttribute(RestConstants.HANDLER_ATTRIBUTE, handler)
            def result = Stub(Result)
            def failure = new Exception('failure')
        when:
            filter.doFilter(request, response, chain)
            filter.onResponse(result, request, response)
            filter.onError(failure, request, response)
        then:
            1 * interceptor.preHandle(request, response, handler) >> true
            1 * chain.doFilter(request, response)
            1 * interceptor.postHandle(request, response, handler, { it.model.result.is(result) })
            1 * interceptor.afterCompletion(request, response, handler, failure)
    }

    def "respects a veto from the interceptor"() {
        when:
            filter.doFilter(request, response, chain)
        then:
            1 * interceptor.preHandle(request, response, _) >> false
            0 * chain._
    }

    def "preserves the exception thrown by the interceptor"() {
        given:
            def failure = new IOException('failure')
            interceptor.preHandle(*_) >> { throw failure }
        when:
            filter.doFilter(request, response, chain)
        then:
            def error = thrown(IOException)
            error.is(failure)
            0 * chain._
    }
}
