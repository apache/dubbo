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
package org.apache.dubbo.metadata.report.identifier;

import org.apache.dubbo.metadata.MetadataConstants;

import java.util.concurrent.ConcurrentHashMap;

import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.Test;

import static org.apache.dubbo.common.constants.CommonConstants.PATH_SEPARATOR;
import static org.apache.dubbo.common.constants.CommonConstants.PROVIDER_SIDE;

/**
 * 2019/1/7
 */
class MetadataIdentifierTest {

    @Test
    void testGetUniqueKey() {
        String interfaceName = "org.apache.dubbo.metadata.integration.InterfaceNameTestService";
        String version = "1.0.0.zk.md";
        String group = null;
        String application = "vic.zk.md";
        MetadataIdentifier providerMetadataIdentifier =
                new MetadataIdentifier(interfaceName, version, group, PROVIDER_SIDE, application);
        Assertions.assertEquals(
                providerMetadataIdentifier.getUniqueKey(KeyTypeEnum.PATH),
                "metadata" + PATH_SEPARATOR + interfaceName + PATH_SEPARATOR
                        + (version == null ? "" : (version + PATH_SEPARATOR))
                        + (group == null ? "" : (group + PATH_SEPARATOR)) + PROVIDER_SIDE + PATH_SEPARATOR
                        + application);
        Assertions.assertEquals(
                providerMetadataIdentifier.getUniqueKey(KeyTypeEnum.UNIQUE_KEY),
                interfaceName
                        + MetadataConstants.KEY_SEPARATOR
                        + (version == null ? "" : version)
                        + MetadataConstants.KEY_SEPARATOR
                        + (group == null ? "" : group)
                        + MetadataConstants.KEY_SEPARATOR
                        + PROVIDER_SIDE
                        + MetadataConstants.KEY_SEPARATOR
                        + application);
    }

    @Test
    void testGetUniqueKeyWithGroupSameAsApplication() {
        MetadataIdentifier identifier =
                new MetadataIdentifier("org.demo.Svc", "1.0.0", "order", PROVIDER_SIDE, "order");
        Assertions.assertEquals(
                "metadata/org.demo.Svc/1.0.0/order/provider/order", identifier.getUniqueKey(KeyTypeEnum.PATH));
    }

    @Test
    void testPutDuplicateIdentifier() {
        ConcurrentHashMap<MetadataIdentifier, Object> map = new ConcurrentHashMap<>();
        map.put(new MetadataIdentifier("com.ServiceInterface", "1.0.0", "gray", "consumer", "testApp"), new Object());
        map.put(new MetadataIdentifier("com.ServiceInterface", "1.0.0", "gray", "consumer", "testApp"), new Object());
        map.put(new MetadataIdentifier("com.ServiceInterface", "1.0.0", "gray", "consumer", "testApp"), new Object());
        Assertions.assertEquals(map.size(), 1);
    }
}
