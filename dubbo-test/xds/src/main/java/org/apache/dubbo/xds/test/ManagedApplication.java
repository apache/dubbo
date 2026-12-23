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
package org.apache.dubbo.xds.test;

import org.apache.dubbo.config.ApplicationConfig;
import org.apache.dubbo.config.ReferenceConfig;
import org.apache.dubbo.config.ServiceConfig;
import org.apache.dubbo.config.bootstrap.DubboBootstrap;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import java.util.function.Function;

/** A plain Triple application. The order process becomes ready after a verified inventory RPC. */
public final class ManagedApplication {
    public interface Inventory {
        String reserve(String order);
    }

    public interface Order {
        String confirm(String reservation);
    }

    private ManagedApplication() {}

    public static void main(String[] args) throws Exception {
        if (args.length != 3) {
            throw new IllegalArgumentException(
                    "Usage: inventory|order|traffic|mutual-inventory|mutual-order application group");
        }
        String group = args[2];
        boolean traffic = "traffic".equals(args[0]);
        boolean mutual = args[0].startsWith("mutual-");
        String role = mutual ? args[0].substring("mutual-".length()) : args[0];
        DubboBootstrap bootstrap = DubboBootstrap.getInstance();
        if (!args[1].isEmpty()) bootstrap.application(new ApplicationConfig(args[1]));
        String expected;
        Function<String, String> invoke;
        if ("inventory".equals(role)) {
            ServiceConfig<Inventory> inventory = new ServiceConfig<>();
            inventory.setInterface(Inventory.class);
            inventory.setGroup(group);
            inventory.setRef(order -> group + ":" + order);
            bootstrap.service(inventory);
            if (!mutual) {
                bootstrap.start().await();
                return;
            }
            ReferenceConfig<Order> reference = reference(Order.class, group);
            bootstrap.reference(reference).start();
            invoke = reference.get()::confirm;
            expected = "confirmed:" + group + ":";
        } else if ("order".equals(role) || traffic) {
            if (mutual) {
                ServiceConfig<Order> order = new ServiceConfig<>();
                order.setInterface(Order.class);
                order.setGroup(group);
                order.setRef(id -> "confirmed:" + group + ":" + id);
                bootstrap.service(order);
            }
            ReferenceConfig<Inventory> reference = reference(Inventory.class, group);
            bootstrap.reference(reference).start();
            invoke = reference.get()::reserve;
            expected = group + ":";
        } else {
            throw new IllegalArgumentException("Unknown role");
        }
        // Neither provider's readiness can depend on the other provider's first RPC.
        Path receipt = Paths.get("inventory".equals(role) ? "/tmp/confirmation" : "/tmp/reservation");
        Files.deleteIfExists(receipt);
        long completed = 0;
        for (int attempt = 0; traffic || attempt < 120; attempt++) {
            String order = UUID.randomUUID().toString();
            String result;
            try {
                result = invoke.apply(order);
            } catch (RuntimeException unavailable) {
                if (traffic) Files.deleteIfExists(receipt);
                TimeUnit.SECONDS.sleep(2);
                continue;
            }
            if (!(expected + order).equals(result)) {
                throw new IllegalStateException("Unexpected peer response");
            }
            if (!traffic || !Files.exists(receipt)) Files.write(receipt, order.getBytes(StandardCharsets.US_ASCII));
            if (traffic) {
                if (++completed % 50 == 0) System.out.println("Verified reservations for " + group + " = " + completed);
                TimeUnit.MILLISECONDS.sleep(200);
                continue;
            }
            System.out.println(role + " outbound RPC verified for " + group);
            bootstrap.await();
            return;
        }
        throw new IllegalStateException(role + " outbound RPC timed out");
    }

    private static <T> ReferenceConfig<T> reference(Class<T> type, String group) {
        ReferenceConfig<T> reference = new ReferenceConfig<>();
        reference.setInterface(type);
        reference.setGroup(group);
        reference.setTimeout(3000);
        reference.setRetries(0);
        return reference;
    }
}
