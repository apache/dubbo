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
package org.apache.dubbo.rpc.cluster.router.condition;

import org.apache.dubbo.common.URL;
import org.apache.dubbo.common.utils.Holder;
import org.apache.dubbo.rpc.Invocation;
import org.apache.dubbo.rpc.Invoker;
import org.apache.dubbo.rpc.RpcInvocation;
import org.apache.dubbo.rpc.cluster.router.MockInvoker;
import org.apache.dubbo.rpc.cluster.router.state.BitList;
import org.apache.dubbo.rpc.cluster.router.state.StateRouter;

import java.util.ArrayList;
import java.util.List;

import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import static org.apache.dubbo.rpc.cluster.Constants.FORCE_KEY;
import static org.apache.dubbo.rpc.cluster.Constants.RULE_KEY;

class ConditionStateRouterTest {
    private static final String LOCAL_HOST = "127.0.0.1";
    private URL SCRIPT_URL = URL.valueOf("condition://0.0.0.0/com.foo.BarService");

    @BeforeAll
    public static void setUpBeforeClass() throws Exception {}

    @BeforeEach
    public void setUp() throws Exception {}

    private URL getRouteUrl(String rule) {
        return SCRIPT_URL.addParameterAndEncoded(RULE_KEY, rule);
    }

    @Test
    void testRoute_matchWhen() {
        Invocation invocation = new RpcInvocation();

        StateRouter router =
                new ConditionStateRouterFactory().getRouter(String.class, getRouteUrl(" => host = 1.2.3.4"));
        boolean matchWhen = ((ConditionStateRouter) router)
                .matchWhen(URL.valueOf("consumer://1.1.1.1/com.foo.BarService"), invocation);
        Assertions.assertTrue(matchWhen);

        router = new ConditionStateRouterFactory()
                .getRouter(String.class, getRouteUrl("host = 2.2.2.2,1.1.1.1,3.3.3.3 => host = 1.2.3.4"));
        matchWhen = ((ConditionStateRouter) router)
                .matchWhen(URL.valueOf("consumer://1.1.1.1/com.foo.BarService"), invocation);
        Assertions.assertTrue(matchWhen);

        router = new ConditionStateRouterFactory()
                .getRouter(
                        String.class, getRouteUrl("host = 2.2.2.2,1.1.1.1,3.3.3.3 & host !=1.1.1.1 => host = 1.2.3.4"));
        matchWhen = ((ConditionStateRouter) router)
                .matchWhen(URL.valueOf("consumer://1.1.1.1/com.foo.BarService"), invocation);
        Assertions.assertFalse(matchWhen);

        router = new ConditionStateRouterFactory()
                .getRouter(
                        String.class, getRouteUrl("host !=4.4.4.4 & host = 2.2.2.2,1.1.1.1,3.3.3.3 => host = 1.2.3.4"));
        matchWhen = ((ConditionStateRouter) router)
                .matchWhen(URL.valueOf("consumer://1.1.1.1/com.foo.BarService"), invocation);
        Assertions.assertTrue(matchWhen);

        router = new ConditionStateRouterFactory()
                .getRouter(
                        String.class, getRouteUrl("host !=4.4.4.* & host = 2.2.2.2,1.1.1.1,3.3.3.3 => host = 1.2.3.4"));
        matchWhen = ((ConditionStateRouter) router)
                .matchWhen(URL.valueOf("consumer://1.1.1.1/com.foo.BarService"), invocation);
        Assertions.assertTrue(matchWhen);

        router = new ConditionStateRouterFactory()
                .getRouter(
                        String.class,
                        getRouteUrl("host = 2.2.2.2,1.1.1.*,3.3.3.3 & host != 1.1.1.1 => host = 1.2.3.4"));
        matchWhen = ((ConditionStateRouter) router)
                .matchWhen(URL.valueOf("consumer://1.1.1.1/com.foo.BarService"), invocation);
        Assertions.assertFalse(matchWhen);

        router = new ConditionStateRouterFactory()
                .getRouter(
                        String.class,
                        getRouteUrl("host = 2.2.2.2,1.1.1.*,3.3.3.3 & host != 1.1.1.2 => host = 1.2.3.4"));
        matchWhen = ((ConditionStateRouter) router)
                .matchWhen(URL.valueOf("consumer://1.1.1.1/com.foo.BarService"), invocation);
        Assertions.assertTrue(matchWhen);
    }

    @Test
    void testRoute_matchFilter() {
        List<Invoker<String>> originInvokers = new ArrayList<Invoker<String>>();
        Invoker<String> invoker1 = new MockInvoker<String>(
                URL.valueOf("dubbo://10.20.3.3:20880/com.foo.BarService?serialization=fastjson"));
        Invoker<String> invoker2 =
                new MockInvoker<String>(URL.valueOf("dubbo://" + LOCAL_HOST + ":20880/com.foo.BarService"));
        Invoker<String> invoker3 =
                new MockInvoker<String>(URL.valueOf("dubbo://" + LOCAL_HOST + ":20880/com.foo.BarService"));
        originInvokers.add(invoker1);
        originInvokers.add(invoker2);
        originInvokers.add(invoker3);
        BitList<Invoker<String>> invokers = new BitList<>(originInvokers);

        System.err.println("The localhost address: " + invoker2.getUrl().getAddress());
        System.err.println(invoker3.getUrl().getAddress());

        StateRouter router1 = new ConditionStateRouterFactory()
                .getRouter(
                        String.class,
                        getRouteUrl("host = " + LOCAL_HOST + " => " + " host = 10.20.3.3")
                                .addParameter(FORCE_KEY, String.valueOf(true)));
        StateRouter router2 = new ConditionStateRouterFactory()
                .getRouter(
                        String.class,
                        getRouteUrl("host = " + LOCAL_HOST + " => " + " host = 10.20.3.* & host != 10.20.3.3")
                                .addParameter(FORCE_KEY, String.valueOf(true)));
        StateRouter router3 = new ConditionStateRouterFactory()
                .getRouter(
                        String.class,
                        getRouteUrl("host = " + LOCAL_HOST + " => " + " host = 10.20.3.3  & host != 10.20.3.3")
                                .addParameter(FORCE_KEY, String.valueOf(true)));
        StateRouter router4 = new ConditionStateRouterFactory()
                .getRouter(
                        String.class,
                        getRouteUrl("host = " + LOCAL_HOST + " => " + " host = 10.20.3.2,10.20.3.3,10.20.3.4")
                                .addParameter(FORCE_KEY, String.valueOf(true)));
        StateRouter router5 = new ConditionStateRouterFactory()
                .getRouter(
                        String.class,
                        getRouteUrl("host = " + LOCAL_HOST + " => " + " host != 10.20.3.3")
                                .addParameter(FORCE_KEY, String.valueOf(true)));
        StateRouter router6 = new ConditionStateRouterFactory()
                .getRouter(
                        String.class,
                        getRouteUrl("host = " + LOCAL_HOST + " => " + " serialization = fastjson")
                                .addParameter(FORCE_KEY, String.valueOf(true)));

        List<Invoker<String>> filteredInvokers1 = router1.route(
                invokers.clone(),
                URL.valueOf("consumer://" + LOCAL_HOST + "/com.foo.BarService"),
                new RpcInvocation(),
                false,
                new Holder<>());
        List<Invoker<String>> filteredInvokers2 = router2.route(
                invokers.clone(),
                URL.valueOf("consumer://" + LOCAL_HOST + "/com.foo.BarService"),
                new RpcInvocation(),
                false,
                new Holder<>());
        List<Invoker<String>> filteredInvokers3 = router3.route(
                invokers.clone(),
                URL.valueOf("consumer://" + LOCAL_HOST + "/com.foo.BarService"),
                new RpcInvocation(),
                false,
                new Holder<>());
        List<Invoker<String>> filteredInvokers4 = router4.route(
                invokers.clone(),
                URL.valueOf("consumer://" + LOCAL_HOST + "/com.foo.BarService"),
                new RpcInvocation(),
                false,
                new Holder<>());
        List<Invoker<String>> filteredInvokers5 = router5.route(
                invokers.clone(),
                URL.valueOf("consumer://" + LOCAL_HOST + "/com.foo.BarService"),
                new RpcInvocation(),
                false,
                new Holder<>());
        List<Invoker<String>> filteredInvokers6 = router6.route(
                invokers.clone(),
                URL.valueOf("consumer://" + LOCAL_HOST + "/com.foo.BarService"),
                new RpcInvocation(),
                false,
                new Holder<>());
        Assertions.assertEquals(1, filteredInvokers1.size());
        Assertions.assertEquals(0, filteredInvokers2.size());
        Assertions.assertEquals(0, filteredInvokers3.size());
        Assertions.assertEquals(1, filteredInvokers4.size());
        Assertions.assertEquals(2, filteredInvokers5.size());
        Assertions.assertEquals(1, filteredInvokers6.size());
    }

    @Test
    void testRoute_shouldFilterTailInvokers() {
        List<Invoker<String>> originInvokers = new ArrayList<Invoker<String>>();
        Invoker<String> targetInvoker =
                new MockInvoker<String>(URL.valueOf("dubbo://10.20.3.3:20880/com.foo.BarService"));
        Invoker<String> tailInvoker =
                new MockInvoker<String>(URL.valueOf("dubbo://10.20.3.4:20880/com.foo.BarService"));
        originInvokers.add(targetInvoker);
        BitList<Invoker<String>> invokers = new BitList<>(originInvokers);
        invokers.add(tailInvoker);

        StateRouter<String> router = new ConditionStateRouterFactory()
                .getRouter(
                        String.class, getRouteUrl("=> host = 10.20.3.3").addParameter(FORCE_KEY, String.valueOf(true)));

        BitList<Invoker<String>> filteredInvokers = router.route(
                invokers,
                URL.valueOf("consumer://" + LOCAL_HOST + "/com.foo.BarService"),
                new RpcInvocation(),
                false,
                new Holder<>());

        Assertions.assertEquals(1, filteredInvokers.size());
        Assertions.assertTrue(filteredInvokers.contains(targetInvoker));
        Assertions.assertFalse(filteredInvokers.contains(tailInvoker));
    }

    @Test
    void testRoute_methodRoute() {
        Invocation invocation = new RpcInvocation("getFoo", "com.foo.BarService", "", new Class<?>[0], new Object[0]);
        // More than one methods, mismatch
        StateRouter router = new ConditionStateRouterFactory()
                .getRouter(String.class, getRouteUrl("methods=getFoo => host = 1.2.3.4"));
        boolean matchWhen = ((ConditionStateRouter) router)
                .matchWhen(
                        URL.valueOf("consumer://1.1.1.1/com.foo.BarService?methods=setFoo,getFoo,findFoo"), invocation);
        Assertions.assertTrue(matchWhen);
        // Exactly one method, match
        matchWhen = ((ConditionStateRouter) router)
                .matchWhen(URL.valueOf("consumer://1.1.1.1/com.foo.BarService?methods=getFoo"), invocation);
        Assertions.assertTrue(matchWhen);
        // Method routing and Other condition routing can work together
        StateRouter router2 = new ConditionStateRouterFactory()
                .getRouter(String.class, getRouteUrl("methods=getFoo & host!=1.1.1.1 => host = 1.2.3.4"));
        matchWhen = ((ConditionStateRouter) router2)
                .matchWhen(URL.valueOf("consumer://1.1.1.1/com.foo.BarService?methods=getFoo"), invocation);
        Assertions.assertFalse(matchWhen);

        StateRouter router3 = new ConditionStateRouterFactory()
                .getRouter(String.class, getRouteUrl("methods=getFoo & host=1.1.1.1 => host = 1.2.3.4"));
        matchWhen = ((ConditionStateRouter) router3)
                .matchWhen(URL.valueOf("consumer://1.1.1.1/com.foo.BarService?methods=getFoo"), invocation);
        Assertions.assertTrue(matchWhen);
        // Test filter condition
        List<Invoker<String>> originInvokers = new ArrayList<Invoker<String>>();
        Invoker<String> invoker1 = new MockInvoker<String>(URL.valueOf("dubbo://10.20.3.3:20880/com.foo.BarService"));
        Invoker<String> invoker2 =
                new MockInvoker<String>(URL.valueOf("dubbo://" + LOCAL_HOST + ":20880/com.foo.BarService"));
        Invoker<String> invoker3 =
                new MockInvoker<String>(URL.valueOf("dubbo://" + LOCAL_HOST + ":20880/com.foo.BarService"));
        originInvokers.add(invoker1);
        originInvokers.add(invoker2);
        originInvokers.add(invoker3);
        BitList<Invoker<String>> invokers = new BitList<>(originInvokers);

        StateRouter router4 = new ConditionStateRouterFactory()
                .getRouter(
                        String.class,
                        getRouteUrl("host = " + LOCAL_HOST + " & methods = getFoo => " + " host = 10.20.3.3")
                                .addParameter(FORCE_KEY, String.valueOf(true)));
        List<Invoker<String>> filteredInvokers1 = router4.route(
                invokers.clone(),
                URL.valueOf("consumer://" + LOCAL_HOST + "/com.foo.BarService"),
                invocation,
                false,
                new Holder<>());
        Assertions.assertEquals(1, filteredInvokers1.size());

        StateRouter router5 = new ConditionStateRouterFactory()
                .getRouter(
                        String.class,
                        getRouteUrl("host = " + LOCAL_HOST + " & methods = unvalidmethod => " + " host = 10.20.3.3")
                                .addParameter(FORCE_KEY, String.valueOf(true)));
        List<Invoker<String>> filteredInvokers2 = router5.route(
                invokers.clone(),
                URL.valueOf("consumer://" + LOCAL_HOST + "/com.foo.BarService"),
                invocation,
                false,
                new Holder<>());
        Assertions.assertEquals(3, filteredInvokers2.size());
        // Request a non-exists method
    }

    @Test
    void testRoute_ReturnFalse() {
        StateRouter router = new ConditionStateRouterFactory()
                .getRouter(String.class, getRouteUrl("host = " + LOCAL_HOST + " => false"));
        List<Invoker<String>> originInvokers = new ArrayList<Invoker<String>>();
        originInvokers.add(new MockInvoker<String>());
        originInvokers.add(new MockInvoker<String>());
        originInvokers.add(new MockInvoker<String>());
        BitList<Invoker<String>> invokers = new BitList<>(originInvokers);

        List<Invoker<String>> filteredInvokers = router.route(
                invokers.clone(),
                URL.valueOf("consumer://" + LOCAL_HOST + "/com.foo.BarService"),
                new RpcInvocation(),
                false,
                new Holder<>());
        Assertions.assertEquals(0, filteredInvokers.size());
    }

    @Test
    void testRoute_ReturnEmpty() {
        StateRouter router =
                new ConditionStateRouterFactory().getRouter(String.class, getRouteUrl("host = " + LOCAL_HOST + " => "));
        List<Invoker<String>> originInvokers = new ArrayList<Invoker<String>>();
        originInvokers.add(new MockInvoker<String>());
        originInvokers.add(new MockInvoker<String>());
        originInvokers.add(new MockInvoker<String>());
        BitList<Invoker<String>> invokers = new BitList<>(originInvokers);

        List<Invoker<String>> filteredInvokers = router.route(
                invokers.clone(),
                URL.valueOf("consumer://" + LOCAL_HOST + "/com.foo.BarService"),
                new RpcInvocation(),
                false,
                new Holder<>());
        Assertions.assertEquals(0, filteredInvokers.size());
    }

    @Test
    void testRoute_ReturnAll() {
        StateRouter router = new ConditionStateRouterFactory()
                .getRouter(String.class, getRouteUrl("host = " + LOCAL_HOST + " => " + " host = " + LOCAL_HOST));
        List<Invoker<String>> originInvokers = new ArrayList<Invoker<String>>();
        originInvokers.add(new MockInvoker<String>(URL.valueOf("dubbo://" + LOCAL_HOST + ":20880/com.foo.BarService")));
        originInvokers.add(new MockInvoker<String>(URL.valueOf("dubbo://" + LOCAL_HOST + ":20880/com.foo.BarService")));
        originInvokers.add(new MockInvoker<String>(URL.valueOf("dubbo://" + LOCAL_HOST + ":20880/com.foo.BarService")));
        BitList<Invoker<String>> invokers = new BitList<>(originInvokers);

        List<Invoker<String>> filteredInvokers = router.route(
                invokers.clone(),
                URL.valueOf("consumer://" + LOCAL_HOST + "/com.foo.BarService"),
                new RpcInvocation(),
                false,
                new Holder<>());
        Assertions.assertEquals(invokers, filteredInvokers);
    }

    @Test
    void testRoute_HostFilter() {
        StateRouter router = new ConditionStateRouterFactory()
                .getRouter(String.class, getRouteUrl("host = " + LOCAL_HOST + " => " + " host = " + LOCAL_HOST));
        List<Invoker<String>> originInvokers = new ArrayList<Invoker<String>>();
        Invoker<String> invoker1 = new MockInvoker<String>(URL.valueOf("dubbo://10.20.3.3:20880/com.foo.BarService"));
        Invoker<String> invoker2 =
                new MockInvoker<String>(URL.valueOf("dubbo://" + LOCAL_HOST + ":20880/com.foo.BarService"));
        Invoker<String> invoker3 =
                new MockInvoker<String>(URL.valueOf("dubbo://" + LOCAL_HOST + ":20880/com.foo.BarService"));
        originInvokers.add(invoker1);
        originInvokers.add(invoker2);
        originInvokers.add(invoker3);
        BitList<Invoker<String>> invokers = new BitList<>(originInvokers);

        List<Invoker<String>> filteredInvokers = router.route(
                invokers.clone(),
                URL.valueOf("consumer://" + LOCAL_HOST + "/com.foo.BarService"),
                new RpcInvocation(),
                false,
                new Holder<>());
        Assertions.assertEquals(2, filteredInvokers.size());
        Assertions.assertEquals(invoker2, filteredInvokers.get(0));
        Assertions.assertEquals(invoker3, filteredInvokers.get(1));
    }

    @Test
    void testRoute_Empty_HostFilter() {
        StateRouter router = new ConditionStateRouterFactory()
                .getRouter(String.class, getRouteUrl(" => " + " host = " + LOCAL_HOST));
        List<Invoker<String>> originInvokers = new ArrayList<Invoker<String>>();
        Invoker<String> invoker1 = new MockInvoker<String>(URL.valueOf("dubbo://10.20.3.3:20880/com.foo.BarService"));
        Invoker<String> invoker2 =
                new MockInvoker<String>(URL.valueOf("dubbo://" + LOCAL_HOST + ":20880/com.foo.BarService"));
        Invoker<String> invoker3 =
                new MockInvoker<String>(URL.valueOf("dubbo://" + LOCAL_HOST + ":20880/com.foo.BarService"));
        originInvokers.add(invoker1);
        originInvokers.add(invoker2);
        originInvokers.add(invoker3);
        BitList<Invoker<String>> invokers = new BitList<>(originInvokers);

        List<Invoker<String>> filteredInvokers = router.route(
                invokers.clone(),
                URL.valueOf("consumer://" + LOCAL_HOST + "/com.foo.BarService"),
                new RpcInvocation(),
                false,
                new Holder<>());
        Assertions.assertEquals(2, filteredInvokers.size());
        Assertions.assertEquals(invoker2, filteredInvokers.get(0));
        Assertions.assertEquals(invoker3, filteredInvokers.get(1));
    }

    @Test
    void testRoute_False_HostFilter() {
        StateRouter router = new ConditionStateRouterFactory()
                .getRouter(String.class, getRouteUrl("true => " + " host = " + LOCAL_HOST));
        List<Invoker<String>> originInvokers = new ArrayList<Invoker<String>>();
        Invoker<String> invoker1 = new MockInvoker<String>(URL.valueOf("dubbo://10.20.3.3:20880/com.foo.BarService"));
        Invoker<String> invoker2 =
                new MockInvoker<String>(URL.valueOf("dubbo://" + LOCAL_HOST + ":20880/com.foo.BarService"));
        Invoker<String> invoker3 =
                new MockInvoker<String>(URL.valueOf("dubbo://" + LOCAL_HOST + ":20880/com.foo.BarService"));
        originInvokers.add(invoker1);
        originInvokers.add(invoker2);
        originInvokers.add(invoker3);
        BitList<Invoker<String>> invokers = new BitList<>(originInvokers);

        List<Invoker<String>> filteredInvokers = router.route(
                invokers.clone(),
                URL.valueOf("consumer://" + LOCAL_HOST + "/com.foo.BarService"),
                new RpcInvocation(),
                false,
                new Holder<>());
        Assertions.assertEquals(2, filteredInvokers.size());
        Assertions.assertEquals(invoker2, filteredInvokers.get(0));
        Assertions.assertEquals(invoker3, filteredInvokers.get(1));
    }

    @Test
    void testRoute_Placeholder() {
        StateRouter router = new ConditionStateRouterFactory()
                .getRouter(String.class, getRouteUrl("host = " + LOCAL_HOST + " => " + " host = $host"));
        List<Invoker<String>> originInvokers = new ArrayList<Invoker<String>>();
        Invoker<String> invoker1 = new MockInvoker<String>(URL.valueOf("dubbo://10.20.3.3:20880/com.foo.BarService"));
        Invoker<String> invoker2 =
                new MockInvoker<String>(URL.valueOf("dubbo://" + LOCAL_HOST + ":20880/com.foo.BarService"));
        Invoker<String> invoker3 =
                new MockInvoker<String>(URL.valueOf("dubbo://" + LOCAL_HOST + ":20880/com.foo.BarService"));
        originInvokers.add(invoker1);
        originInvokers.add(invoker2);
        originInvokers.add(invoker3);
        BitList<Invoker<String>> invokers = new BitList<>(originInvokers);

        List<Invoker<String>> filteredInvokers = router.route(
                invokers.clone(),
                URL.valueOf("consumer://" + LOCAL_HOST + "/com.foo.BarService"),
                new RpcInvocation(),
                false,
                new Holder<>());
        Assertions.assertEquals(2, filteredInvokers.size());
        Assertions.assertEquals(invoker2, filteredInvokers.get(0));
        Assertions.assertEquals(invoker3, filteredInvokers.get(1));
    }

    @Test
    void testRoute_NoForce() {
        StateRouter router = new ConditionStateRouterFactory()
                .getRouter(String.class, getRouteUrl("host = " + LOCAL_HOST + " => " + " host = 1.2.3.4"));
        List<Invoker<String>> originInvokers = new ArrayList<Invoker<String>>();
        Invoker<String> invoker1 = new MockInvoker<String>(URL.valueOf("dubbo://10.20.3.3:20880/com.foo.BarService"));
        Invoker<String> invoker2 =
                new MockInvoker<String>(URL.valueOf("dubbo://" + LOCAL_HOST + ":20880/com.foo.BarService"));
        Invoker<String> invoker3 =
                new MockInvoker<String>(URL.valueOf("dubbo://" + LOCAL_HOST + ":20880/com.foo.BarService"));
        originInvokers.add(invoker1);
        originInvokers.add(invoker2);
        originInvokers.add(invoker3);
        BitList<Invoker<String>> invokers = new BitList<>(originInvokers);

        List<Invoker<String>> filteredInvokers = router.route(
                invokers.clone(),
                URL.valueOf("consumer://" + LOCAL_HOST + "/com.foo.BarService"),
                new RpcInvocation(),
                false,
                new Holder<>());
        Assertions.assertEquals(invokers, filteredInvokers);
    }

    @Test
    void testRoute_Force() {
        StateRouter router = new ConditionStateRouterFactory()
                .getRouter(
                        String.class,
                        getRouteUrl("host = " + LOCAL_HOST + " => " + " host = 1.2.3.4")
                                .addParameter(FORCE_KEY, String.valueOf(true)));
        List<Invoker<String>> originInvokers = new ArrayList<Invoker<String>>();
        Invoker<String> invoker1 = new MockInvoker<String>(URL.valueOf("dubbo://10.20.3.3:20880/com.foo.BarService"));
        Invoker<String> invoker2 =
                new MockInvoker<String>(URL.valueOf("dubbo://" + LOCAL_HOST + ":20880/com.foo.BarService"));
        Invoker<String> invoker3 =
                new MockInvoker<String>(URL.valueOf("dubbo://" + LOCAL_HOST + ":20880/com.foo.BarService"));
        originInvokers.add(invoker1);
        originInvokers.add(invoker2);
        originInvokers.add(invoker3);
        BitList<Invoker<String>> invokers = new BitList<>(originInvokers);

        List<Invoker<String>> filteredInvokers = router.route(
                invokers.clone(),
                URL.valueOf("consumer://" + LOCAL_HOST + "/com.foo.BarService"),
                new RpcInvocation(),
                false,
                new Holder<>());
        Assertions.assertEquals(0, filteredInvokers.size());
    }

    @Test
    void testRoute_Arguments() {
        StateRouter router = new ConditionStateRouterFactory()
                .getRouter(
                        String.class,
                        getRouteUrl("arguments[0] = a " + " => " + " host = 1.2.3.4")
                                .addParameter(FORCE_KEY, String.valueOf(true)));
        List<Invoker<String>> originInvokers = new ArrayList<>();
        Invoker<String> invoker1 = new MockInvoker<>(URL.valueOf("dubbo://10.20.3.3:20880/com.foo.BarService"));
        Invoker<String> invoker2 =
                new MockInvoker<>(URL.valueOf("dubbo://" + LOCAL_HOST + ":20880/com.foo.BarService"));
        Invoker<String> invoker3 =
                new MockInvoker<>(URL.valueOf("dubbo://" + LOCAL_HOST + ":20880/com.foo.BarService"));
        originInvokers.add(invoker1);
        originInvokers.add(invoker2);
        originInvokers.add(invoker3);
        BitList<Invoker<String>> invokers = new BitList<>(originInvokers);

        RpcInvocation invocation = new RpcInvocation();
        String p = "a";
        invocation.setArguments(new Object[] {null});
        List<Invoker<String>> filteredInvokers = router.route(
                invokers.clone(),
                URL.valueOf("consumer://" + LOCAL_HOST + "/com.foo.BarService"),
                invocation,
                false,
                new Holder<>());
        Assertions.assertEquals(3, filteredInvokers.size());

        invocation.setArguments(new Object[] {p});
        filteredInvokers = router.route(
                invokers.clone(),
                URL.valueOf("consumer://" + LOCAL_HOST + "/com.foo.BarService"),
                invocation,
                false,
                new Holder<>());
        Assertions.assertEquals(0, filteredInvokers.size());

        router = new ConditionStateRouterFactory()
                .getRouter(
                        String.class,
                        getRouteUrl("arguments = b " + " => " + " host = 1.2.3.4")
                                .addParameter(FORCE_KEY, String.valueOf(true)));
        filteredInvokers = router.route(
                invokers.clone(),
                URL.valueOf("consumer://" + LOCAL_HOST + "/com.foo.BarService"),
                invocation,
                false,
                new Holder<>());
        Assertions.assertEquals(3, filteredInvokers.size());

        router = new ConditionStateRouterFactory()
                .getRouter(
                        String.class,
                        getRouteUrl("arguments[10].inner = a " + " => " + " host = 1.2.3.4")
                                .addParameter(FORCE_KEY, String.valueOf(true)));
        filteredInvokers = router.route(
                invokers.clone(),
                URL.valueOf("consumer://" + LOCAL_HOST + "/com.foo.BarService"),
                invocation,
                false,
                new Holder<>());
        Assertions.assertEquals(3, filteredInvokers.size());

        int integer = 1;
        invocation.setArguments(new Object[] {integer});
        router = new ConditionStateRouterFactory()
                .getRouter(
                        String.class,
                        getRouteUrl("arguments[0].inner = 1 " + " => " + " host = 1.2.3.4")
                                .addParameter(FORCE_KEY, String.valueOf(true)));
        filteredInvokers = router.route(
                invokers.clone(),
                URL.valueOf("consumer://" + LOCAL_HOST + "/com.foo.BarService"),
                invocation,
                false,
                new Holder<>());
        Assertions.assertEquals(0, filteredInvokers.size());
    }

    @Test
    void testRoute_Attachments() {
        StateRouter router = new ConditionStateRouterFactory()
                .getRouter(
                        String.class,
                        getRouteUrl("attachments[foo] = a " + " => " + " host = 1.2.3.4")
                                .addParameter(FORCE_KEY, String.valueOf(true)));
        List<Invoker<String>> originInvokers = new ArrayList<>();
        Invoker<String> invoker1 =
                new MockInvoker<>(URL.valueOf("dubbo://10.20.3.3:20880/com.foo.BarService?region=hangzhou"));
        Invoker<String> invoker2 =
                new MockInvoker<>(URL.valueOf("dubbo://" + LOCAL_HOST + ":20880/com.foo.BarService"));
        Invoker<String> invoker3 =
                new MockInvoker<>(URL.valueOf("dubbo://" + LOCAL_HOST + ":20880/com.foo.BarService"));
        originInvokers.add(invoker1);
        originInvokers.add(invoker2);
        originInvokers.add(invoker3);
        BitList<Invoker<String>> invokers = new BitList<>(originInvokers);

        RpcInvocation invocation = new RpcInvocation();
        List<Invoker<String>> filteredInvokers = router.route(
                invokers.clone(),
                URL.valueOf("consumer://" + LOCAL_HOST + "/com.foo.BarService"),
                invocation,
                false,
                new Holder<>());
        Assertions.assertEquals(3, filteredInvokers.size());

        invocation.setAttachment("foo", "a");
        filteredInvokers = router.route(
                invokers.clone(),
                URL.valueOf("consumer://" + LOCAL_HOST + "/com.foo.BarService"),
                invocation,
                false,
                new Holder<>());
        Assertions.assertEquals(0, filteredInvokers.size());

        router = new ConditionStateRouterFactory()
                .getRouter(
                        String.class,
                        getRouteUrl("attachments = a " + " => " + " host = 1.2.3.4")
                                .addParameter(FORCE_KEY, String.valueOf(true)));
        filteredInvokers = router.route(
                invokers.clone(),
                URL.valueOf("consumer://" + LOCAL_HOST + "/com.foo.BarService"),
                invocation,
                false,
                new Holder<>());
        Assertions.assertEquals(3, filteredInvokers.size());

        router = new ConditionStateRouterFactory()
                .getRouter(
                        String.class,
                        getRouteUrl("attachments[foo] = a " + " => " + " region = hangzhou")
                                .addParameter(FORCE_KEY, String.valueOf(true)));
        filteredInvokers = router.route(
                invokers.clone(),
                URL.valueOf("consumer://" + LOCAL_HOST + "/com.foo.BarService"),
                invocation,
                false,
                new Holder<>());
        Assertions.assertEquals(1, filteredInvokers.size());
    }

    @Test
    void testRoute_Range_Pattern() {
        StateRouter router = new ConditionStateRouterFactory()
                .getRouter(
                        String.class,
                        getRouteUrl("attachments[user_id] = 1~100 " + " => " + " region=hangzhou")
                                .addParameter(FORCE_KEY, String.valueOf(true)));
        List<Invoker<String>> originInvokers = new ArrayList<>();
        Invoker<String> invoker1 =
                new MockInvoker<>(URL.valueOf("dubbo://10.20.3.3:20880/com.foo.BarService?region=hangzhou"));
        Invoker<String> invoker2 =
                new MockInvoker<>(URL.valueOf("dubbo://" + LOCAL_HOST + ":20880/com.foo.BarService"));
        Invoker<String> invoker3 =
                new MockInvoker<>(URL.valueOf("dubbo://" + LOCAL_HOST + ":20880/com.foo.BarService"));
        originInvokers.add(invoker1);
        originInvokers.add(invoker2);
        originInvokers.add(invoker3);
        BitList<Invoker<String>> invokers = new BitList<>(originInvokers);

        RpcInvocation invocation = new RpcInvocation();
        List<Invoker<String>> filteredInvokers = router.route(
                invokers.clone(),
                URL.valueOf("consumer://" + LOCAL_HOST + "/com.foo.BarService"),
                invocation,
                false,
                new Holder<>());
        Assertions.assertEquals(3, filteredInvokers.size());

        invocation.setAttachment("user_id", "80");
        filteredInvokers = router.route(
                invokers.clone(),
                URL.valueOf("consumer://" + LOCAL_HOST + "/com.foo.BarService"),
                invocation,
                false,
                new Holder<>());
        Assertions.assertEquals(1, filteredInvokers.size());

        invocation.setAttachment("user_id", "101");
        filteredInvokers = router.route(
                invokers.clone(),
                URL.valueOf("consumer://" + LOCAL_HOST + "/com.foo.BarService"),
                invocation,
                false,
                new Holder<>());
        Assertions.assertEquals(3, filteredInvokers.size());

        router = new ConditionStateRouterFactory()
                .getRouter(
                        String.class,
                        getRouteUrl("attachments[user_id] = ~100 " + " => " + " region = hangzhou")
                                .addParameter(FORCE_KEY, String.valueOf(true)));
        invocation.setAttachment("user_id", "1");
        filteredInvokers = router.route(
                invokers.clone(),
                URL.valueOf("consumer://" + LOCAL_HOST + "/com.foo.BarService"),
                invocation,
                false,
                new Holder<>());
        Assertions.assertEquals(1, filteredInvokers.size());

        router = new ConditionStateRouterFactory()
                .getRouter(
                        String.class,
                        getRouteUrl("attachments[user_id] = ~100 " + " => " + " region = hangzhou")
                                .addParameter(FORCE_KEY, String.valueOf(true)));
        invocation.setAttachment("user_id", "101");
        filteredInvokers = router.route(
                invokers.clone(),
                URL.valueOf("consumer://" + LOCAL_HOST + "/com.foo.BarService"),
                invocation,
                false,
                new Holder<>());
        Assertions.assertEquals(3, filteredInvokers.size());

        router = new ConditionStateRouterFactory()
                .getRouter(
                        String.class,
                        getRouteUrl("attachments[user_id] = 100~ " + " => " + " region = hangzhou")
                                .addParameter(FORCE_KEY, String.valueOf(true)));
        invocation.setAttachment("user_id", "101");
        filteredInvokers = router.route(
                invokers.clone(),
                URL.valueOf("consumer://" + LOCAL_HOST + "/com.foo.BarService"),
                invocation,
                false,
                new Holder<>());
        Assertions.assertEquals(1, filteredInvokers.size());

        invocation.setAttachment("user_id", "99");
        filteredInvokers = router.route(
                invokers.clone(),
                URL.valueOf("consumer://" + LOCAL_HOST + "/com.foo.BarService"),
                invocation,
                false,
                new Holder<>());
        Assertions.assertEquals(3, filteredInvokers.size());

        // Non-numeric and negative values should not be coerced to 0
        router = new ConditionStateRouterFactory()
                .getRouter(
                        String.class,
                        getRouteUrl("attachments[user_id] = 0~100 " + " => " + " region = hangzhou")
                                .addParameter(FORCE_KEY, String.valueOf(true)));
        invocation.setAttachment("user_id", "abc");
        filteredInvokers = router.route(
                invokers.clone(),
                URL.valueOf("consumer://" + LOCAL_HOST + "/com.foo.BarService"),
                invocation,
                false,
                new Holder<>());
        Assertions.assertEquals(3, filteredInvokers.size());

        invocation.setAttachment("user_id", "-5");
        filteredInvokers = router.route(
                invokers.clone(),
                URL.valueOf("consumer://" + LOCAL_HOST + "/com.foo.BarService"),
                invocation,
                false,
                new Holder<>());
        Assertions.assertEquals(3, filteredInvokers.size());

        router = new ConditionStateRouterFactory()
                .getRouter(
                        String.class,
                        getRouteUrl("attachments[user_id] = -10~-1 " + " => " + " region = hangzhou")
                                .addParameter(FORCE_KEY, String.valueOf(true)));
        filteredInvokers = router.route(
                invokers.clone(),
                URL.valueOf("consumer://" + LOCAL_HOST + "/com.foo.BarService"),
                invocation,
                false,
                new Holder<>());
        Assertions.assertEquals(1, filteredInvokers.size());

        // Missing argument should not match ~100 as 0 or * in wildcard pattern
        router = new ConditionStateRouterFactory()
                .getRouter(
                        String.class,
                        getRouteUrl("arguments[0] = ~100 " + " => " + " region = hangzhou")
                                .addParameter(FORCE_KEY, String.valueOf(true)));
        filteredInvokers = router.route(
                invokers.clone(),
                URL.valueOf("consumer://" + LOCAL_HOST + "/com.foo.BarService"),
                new RpcInvocation(),
                false,
                new Holder<>());
        Assertions.assertEquals(3, filteredInvokers.size());

        router = new ConditionStateRouterFactory()
                .getRouter(
                        String.class,
                        getRouteUrl("arguments[0] = * " + " => " + " region = hangzhou")
                                .addParameter(FORCE_KEY, String.valueOf(true)));
        filteredInvokers = router.route(
                invokers.clone(),
                URL.valueOf("consumer://" + LOCAL_HOST + "/com.foo.BarService"),
                new RpcInvocation(),
                false,
                new Holder<>());
        Assertions.assertEquals(3, filteredInvokers.size());
    }

    @Test
    void testRoute_Key_Not_Exist() {
        StateRouter router = new ConditionStateRouterFactory()
                .getRouter(
                        String.class,
                        getRouteUrl("when_key=a " + " => " + " not_exist_then_key = any_value")
                                .addParameter(FORCE_KEY, String.valueOf(true)));
        List<Invoker<String>> originInvokers = new ArrayList<>();
        Invoker<String> invoker1 =
                new MockInvoker<>(URL.valueOf("dubbo://10.20.3.3:20880/com.foo.BarService?then_key=a"));
        Invoker<String> invoker2 =
                new MockInvoker<>(URL.valueOf("dubbo://" + LOCAL_HOST + ":20880/com.foo.BarService"));
        Invoker<String> invoker3 =
                new MockInvoker<>(URL.valueOf("dubbo://" + LOCAL_HOST + ":20880/com.foo.BarService"));
        originInvokers.add(invoker1);
        originInvokers.add(invoker2);
        originInvokers.add(invoker3);
        BitList<Invoker<String>> invokers = new BitList<>(originInvokers);

        URL consumer = URL.valueOf("consumer://" + LOCAL_HOST + "/com.foo.BarService?when_key=a");

        List<Invoker<String>> filteredInvokers = router.route(invokers.clone(), consumer, null, false, new Holder<>());
        Assertions.assertEquals(0, filteredInvokers.size());

        router = new ConditionStateRouterFactory()
                .getRouter(
                        String.class,
                        getRouteUrl("not_exist_when_key=a " + " => " + " then_key = a")
                                .addParameter(FORCE_KEY, String.valueOf(true)));
        filteredInvokers = router.route(invokers, consumer, null, false, new Holder<>());
        Assertions.assertEquals(3, filteredInvokers.size());
    }

    @Test
    void testRoute_Multiple_Conditions() {
        List<Invoker<String>> originInvokers = new ArrayList<>();
        Invoker<String> invoker1 = new MockInvoker<>(URL.valueOf("dubbo://10.20.3.3:20880/com.foo.BarService"));
        Invoker<String> invoker2 =
                new MockInvoker<>(URL.valueOf("dubbo://" + LOCAL_HOST + ":20880/com.foo.BarService"));
        Invoker<String> invoker3 =
                new MockInvoker<>(URL.valueOf("dubbo://" + LOCAL_HOST + ":20880/com.foo.BarService"));
        originInvokers.add(invoker1);
        originInvokers.add(invoker2);
        originInvokers.add(invoker3);
        BitList<Invoker<String>> invokers = new BitList<>(originInvokers);

        RpcInvocation invocation = new RpcInvocation();
        String p = "a";
        invocation.setArguments(new Object[] {p});

        // all conditions match
        URL consumer1 = URL.valueOf("consumer://" + LOCAL_HOST + "/com.foo.BarService?application=consumer_app");
        StateRouter router = new ConditionStateRouterFactory()
                .getRouter(
                        String.class,
                        getRouteUrl("application=consumer_app&arguments[0]=a" + " => " + " host = " + LOCAL_HOST)
                                .addParameter(FORCE_KEY, String.valueOf(true)));
        List<Invoker<String>> filteredInvokers =
                router.route(invokers.clone(), consumer1, invocation, false, new Holder<>());
        Assertions.assertEquals(2, filteredInvokers.size());

        // one of the conditions does not match
        URL consume2 = URL.valueOf("consumer://" + LOCAL_HOST + "/com.foo.BarService?application=another_consumer_app");
        StateRouter router2 = new ConditionStateRouterFactory()
                .getRouter(
                        String.class,
                        getRouteUrl("application=consumer_app&arguments[0]=a" + " => " + " host = " + LOCAL_HOST)
                                .addParameter(FORCE_KEY, String.valueOf(true)));
        filteredInvokers = router2.route(invokers.clone(), consume2, invocation, false, new Holder<>());
        Assertions.assertEquals(3, filteredInvokers.size());
    }
}
