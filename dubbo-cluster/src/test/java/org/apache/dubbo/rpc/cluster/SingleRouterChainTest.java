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
package org.apache.dubbo.rpc.cluster;

import org.apache.dubbo.common.URL;
import org.apache.dubbo.common.utils.Holder;
import org.apache.dubbo.rpc.Invocation;
import org.apache.dubbo.rpc.Invoker;
import org.apache.dubbo.rpc.RpcInvocation;
import org.apache.dubbo.rpc.cluster.PreRoutingRouter.RoutingConflictException;
import org.apache.dubbo.rpc.cluster.router.AbstractRouter;
import org.apache.dubbo.rpc.cluster.router.RouterResult;
import org.apache.dubbo.rpc.cluster.router.RouterSnapshotNode;
import org.apache.dubbo.rpc.cluster.router.RouterSnapshotSwitcher;
import org.apache.dubbo.rpc.cluster.router.state.AbstractStateRouter;
import org.apache.dubbo.rpc.cluster.router.state.BitList;
import org.apache.dubbo.rpc.cluster.router.state.StateRouter;
import org.apache.dubbo.rpc.model.FrameworkModel;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.function.Function;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class SingleRouterChainTest {
    private final FrameworkModel framework = new FrameworkModel();
    private final URL url = URL.valueOf("tri://localhost/Business?xds.router-combination=restrict")
            .setScopeModel(framework.newApplication().getDefaultModule());
    private final List<String> events = new ArrayList<>();
    private final Invoker<Object> first = provider(1);
    private final Invoker<Object> second = provider(2);
    private final BitList<Invoker<Object>> available = new BitList<>(Arrays.asList(first, second));

    @AfterEach
    void close() {
        framework.destroy();
    }

    @Test
    void ordinaryReferencesKeepStateThenCommonOrderEvenWithTripleProtocol() {
        for (boolean snapshot : new boolean[] {false, true}) {
            events.clear();
            SingleRouterChain<Object> chain = chain(
                    Arrays.asList(new CommonRouter("low", -10000), new CommonRouter("high", 10)),
                    Collections.singletonList(new FilterState(list -> list)));
            assertEquals(available, execute(chain, available, new RpcInvocation(), snapshot));
            assertEquals(Arrays.asList("state", "low", "high"), events);
        }
    }

    @Test
    void explicitSelectionRunsOnceBeforeStateAndKeepsBitmapOriginInBothPaths() {
        for (boolean snapshot : new boolean[] {false, true}) {
            events.clear();
            SelectionRouter selection = new SelectionRouter(false);
            FilterState state = new FilterState(list -> {
                assertSame(available.getOriginList(), list.getOriginList());
                assertEquals(Collections.singletonList(second), list);
                return list;
            });
            SingleRouterChain<Object> chain = chain(
                    Arrays.asList(new CommonRouter("common", -20000), selection), Collections.singletonList(state));
            RpcInvocation invocation = new RpcInvocation();
            assertEquals(Collections.singletonList(second), execute(chain, available, invocation, snapshot));
            assertEquals(Arrays.asList("selection", "state", "common"), events);
            assertTrue(invocation.getAttributes().isEmpty(), "Routing guard must not leak to retry invocations");
            assertEquals(2, available.size());
        }
    }

    @Test
    void strictValidatesStateEmptyBeforeItsFailFastReturnAndDoesNotRunOrdinaryRouter() {
        for (boolean snapshot : new boolean[] {false, true}) {
            events.clear();
            SingleRouterChain<Object> chain = chain(
                    Arrays.asList(new SelectionRouter(false), new CommonRouter("common", 0)),
                    Collections.singletonList(new FilterState(list -> new BitList<>(list.getOriginList(), true))));
            RpcInvocation invocation = new RpcInvocation();
            assertThrows(RoutingConflictException.class, () -> execute(chain, available, invocation, snapshot));
            assertEquals(Arrays.asList("selection", "state"), events);
            assertTrue(invocation.getAttributes().isEmpty());
        }
    }

    @Test
    void validatesStateBoundaryBeforeASecondStateRouterCanRestoreCandidates() {
        for (boolean snapshot : new boolean[] {false, true}) {
            events.clear();
            SingleRouterChain<Object> chain = chain(
                    Collections.singletonList(new SelectionRouter(false, true)),
                    Arrays.asList(
                            new FilterState(list -> {
                                BitList<Invoker<Object>> narrowed = list.clone();
                                narrowed.remove(first);
                                return narrowed;
                            }),
                            new FilterState(list -> {
                                fail("Strict conflict must be detected before the next state router");
                                return available.clone();
                            })));
            assertThrows(
                    RoutingConflictException.class, () -> execute(chain, available, new RpcInvocation(), snapshot));
        }
    }

    @Test
    void restrictEmptyIsTerminalEvenWithLegacyFailFastDisabled() {
        for (boolean snapshot : new boolean[] {false, true}) {
            events.clear();
            SingleRouterChain<Object> chain = new SingleRouterChain<>(
                    Arrays.asList(new SelectionRouter(true), new CommonRouter("fallback", 0)),
                    Collections.singletonList(new FilterState(list -> new BitList<>(list.getOriginList(), true))),
                    false,
                    new RouterSnapshotSwitcher());
            chain.setInvokers(available);
            assertTrue(execute(chain, available, new RpcInvocation(), snapshot).isEmpty());
            assertEquals(Arrays.asList("selection", "state"), events);
        }
    }

    @Test
    void ordinaryExpansionAndInPlaceEmptyAreValidatedBeforeNeedContinueFalse() {
        for (boolean snapshot : new boolean[] {false, true}) {
            for (boolean expand : new boolean[] {false, true}) {
                CommonRouter terminal = new CommonRouter("terminal", 0) {
                    @Override
                    public <T> RouterResult<Invoker<T>> route(
                            List<Invoker<T>> list, URL url, Invocation invocation, boolean print) {
                        if (expand) {
                            list.add((Invoker<T>) first);
                        } else {
                            list.clear();
                        }
                        return new RouterResult<>(false, list, null);
                    }
                };
                SingleRouterChain<Object> chain =
                        chain(Arrays.asList(new SelectionRouter(expand), terminal), Collections.emptyList());
                assertThrows(
                        RoutingConflictException.class, () -> execute(chain, available, new RpcInvocation(), snapshot));
            }
        }
    }

    @Test
    void stateRouterCannotSwallowAConflictAndRestoreItsOriginalCandidates() {
        for (boolean snapshot : new boolean[] {false, true}) {
            events.clear();
            RoutingConflictException[] swallowed = new RoutingConflictException[1];
            AbstractStateRouter<Object> swallowing = new AbstractStateRouter<Object>(url) {
                @Override
                protected boolean supportContinueRoute() {
                    return true;
                }

                @Override
                protected BitList<Invoker<Object>> doRoute(
                        BitList<Invoker<Object>> list,
                        URL url,
                        Invocation invocation,
                        boolean print,
                        Holder<RouterSnapshotNode<Object>> holder,
                        Holder<String> message) {
                    try {
                        return continueRoute(new BitList<>(list.getOriginList(), true), url, invocation, print, holder);
                    } catch (RoutingConflictException conflict) {
                        swallowed[0] = conflict;
                        return list;
                    }
                }
            };
            SingleRouterChain<Object> chain = chain(
                    Arrays.asList(new SelectionRouter(false), new CommonRouter("common", 0)),
                    Collections.singletonList(swallowing));
            RoutingConflictException rejected = assertThrows(
                    RoutingConflictException.class, () -> execute(chain, available, new RpcInvocation(), snapshot));
            assertNotNull(swallowed[0]);
            assertSame(swallowed[0], rejected, "The chain must preserve the original terminal rejection");
            assertEquals(Collections.singletonList("selection"), events);
        }
    }

    @Test
    void snapshotShowsSelectionBeforeStateAndCommonRouter() {
        SingleRouterChain<Object> chain = chain(
                Arrays.asList(new SelectionRouter(false), new CommonRouter("common", 0)),
                Collections.singletonList(new FilterState(list -> list)));
        RouterSnapshotNode<Object> snapshot = chain.buildRouterSnapshot(url, available, new RpcInvocation());
        String text = snapshot.toString();
        assertTrue(text.indexOf("SelectionRouter") < text.indexOf("FilterState"));
        assertTrue(text.indexOf("FilterState") < text.indexOf("CommonRouter"));
        assertEquals(Collections.singletonList(second), snapshot.getChainOutputInvokers());
        assertEquals(2, snapshot.getNextNode().get(0).getBeforeSize());
        assertEquals(1, snapshot.getNextNode().get(0).getNodeOutputSize());
    }

    @Test
    @SuppressWarnings("unchecked")
    void asynchronousChainSwitchUsesMatchingOriginForOldAndNewSnapshots() throws Exception {
        SingleRouterChain<Object> main =
                chain(Collections.singletonList(new SelectionRouter(false)), Collections.emptyList());
        SingleRouterChain<Object> backup =
                chain(Collections.singletonList(new SelectionRouter(false)), Collections.emptyList());
        RouterChain<Object> chain = new RouterChain<>(new SingleRouterChain[] {main, backup});
        chain.setInvokers(available, () -> {});
        BitList<Invoker<Object>> changed = new BitList<>(Arrays.asList(first, second, provider(3)));
        CompletableFuture.runAsync(() -> chain.setInvokers(changed, () -> {
                    RpcInvocation invocation = new RpcInvocation();
                    assertSame(backup, chain.getSingleChain(url, available, invocation));
                    assertSame(main, chain.getSingleChain(url, changed, invocation));
                    assertEquals(Collections.singletonList(second), backup.route(url, available, invocation));
                    assertEquals(Collections.singletonList(second), main.route(url, changed, new RpcInvocation()));
                    assertEquals(
                            Collections.singletonList(second),
                            main.buildRouterSnapshot(url, changed, new RpcInvocation())
                                    .getChainOutputInvokers());
                }))
                .get(5, TimeUnit.SECONDS);
        assertSame(main, chain.getSingleChain(url, changed, new RpcInvocation()));
        assertThrows(IllegalStateException.class, () -> main.route(url, available, new RpcInvocation()));
    }

    private List<Invoker<Object>> execute(
            SingleRouterChain<Object> chain, BitList<Invoker<Object>> input, Invocation invocation, boolean snapshot) {
        return snapshot
                ? chain.buildRouterSnapshot(url, input, invocation).getChainOutputInvokers()
                : chain.route(url, input, invocation);
    }

    private SingleRouterChain<Object> chain(List<Router> routers, List<StateRouter<Object>> states) {
        SingleRouterChain<Object> chain = new SingleRouterChain<>(routers, states, true, new RouterSnapshotSwitcher());
        chain.setInvokers(available);
        return chain;
    }

    @SuppressWarnings("unchecked")
    private Invoker<Object> provider(int port) {
        Invoker<Object> provider = mock(Invoker.class);
        when(provider.getUrl()).thenReturn(url.setPort(port));
        return provider;
    }

    private class CommonRouter extends AbstractRouter {
        private final String name;

        CommonRouter(String name, int priority) {
            super(SingleRouterChainTest.this.url);
            this.name = name;
            setPriority(priority);
        }

        @Override
        public <T> List<Invoker<T>> route(List<Invoker<T>> list, URL url, Invocation invocation) {
            events.add(name);
            return list;
        }
    }

    private final class SelectionRouter extends CommonRouter implements PreRoutingRouter {
        private final boolean restrict;
        private final boolean selectAll;

        SelectionRouter(boolean restrict) {
            this(restrict, false);
        }

        SelectionRouter(boolean restrict, boolean selectAll) {
            super("selection", 10);
            this.restrict = restrict;
            this.selectAll = selectAll;
        }

        @Override
        public <T> List<Invoker<T>> route(List<Invoker<T>> list, URL url, Invocation invocation) {
            events.add("selection");
            return selectAll ? list : Collections.singletonList(list.get(1));
        }

        @Override
        public <T> void validateCandidates(
                List<Invoker<T>> previous, List<Invoker<T>> result, URL url, Invocation invocation, String routerName) {
            if (!previous.containsAll(result) || (!restrict && !result.containsAll(previous))) {
                throw new RoutingConflictException("Conflict: " + routerName);
            }
        }
    }

    private final class FilterState extends AbstractStateRouter<Object> {
        private final Function<BitList<Invoker<Object>>, BitList<Invoker<Object>>> filter;

        FilterState(Function<BitList<Invoker<Object>>, BitList<Invoker<Object>>> filter) {
            super(SingleRouterChainTest.this.url);
            this.filter = filter;
        }

        @Override
        protected BitList<Invoker<Object>> doRoute(
                BitList<Invoker<Object>> list,
                URL url,
                Invocation invocation,
                boolean print,
                Holder<RouterSnapshotNode<Object>> holder,
                Holder<String> message) {
            events.add("state");
            return filter.apply(list);
        }
    }
}
