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
package org.apache.dubbo.xds.managed;

import org.apache.dubbo.xds.workload.v2.RevisionSet;

import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.regex.Pattern;

/** A hint for one resolved local target. Only EDS supplies addresses. */
public final class MetadataRevisions {
    private static final Pattern REVISION = Pattern.compile("[0-9a-f]{32}");
    private static final Pattern GENERATION = Pattern.compile("[0-9a-f]{64}");
    private final String application;
    private final String generation;
    private final Set<String> revisions;
    private final String authority;
    private final Map<String, String> members;

    private MetadataRevisions(
            String application,
            String generation,
            Set<String> revisions,
            String authority,
            Map<String, String> members) {
        this.authority = authority;
        this.members = Collections.unmodifiableMap(members);
        this.application = application;
        this.generation = generation;
        this.revisions = Collections.unmodifiableSet(revisions);
    }

    static boolean valid(String revision) {
        return revision != null && REVISION.matcher(revision).matches();
    }

    public static MetadataRevisions parse(RevisionSet value, String application) {
        String generation = value.getGeneration();
        if (application.isEmpty()
                || !application.equals(value.getApplication())
                || !GENERATION.matcher(generation).matches()) {
            return null;
        }
        Set<String> revisions = new HashSet<>();
        for (String revision : value.getRevisionsList()) {
            if (!valid(revision) || !revisions.add(revision) || revisions.size() > 64) return null;
        }
        String authority = value.getAuthority();
        Map<String, String> raw = value.getMembersMap();
        if (raw.size() > 2048
                || (!raw.isEmpty() && !GENERATION.matcher(authority).matches())
                || (raw.isEmpty() && !authority.isEmpty())) return null;
        Map<String, String> members = new HashMap<>();
        for (Map.Entry<String, String> entry : raw.entrySet()) {
            String stamp = entry.getValue();
            if (!valid(entry.getKey()) || !valid(stamp)) return null;
            members.put(entry.getKey(), stamp);
        }
        return revisions.isEmpty()
                ? null
                : new MetadataRevisions(application, generation, revisions, authority, members);
    }

    public boolean sameAuthority(MetadataRevisions previous) {
        return previous != null
                && !authority.isEmpty()
                && authority.equals(previous.authority)
                && application.equals(previous.application);
    }

    public boolean sameMember(MetadataRevisions previous, String key) {
        return sameAuthority(previous)
                && key != null
                && members.containsKey(key)
                && members.get(key).equals(previous.members.get(key));
    }

    public boolean matches(String app, String revision) {
        return application.equals(app) && revisions.contains(revision);
    }

    @Override
    public boolean equals(Object other) {
        if (!(other instanceof MetadataRevisions)) return false;
        MetadataRevisions that = (MetadataRevisions) other;
        return application.equals(that.application)
                && generation.equals(that.generation)
                && revisions.equals(that.revisions)
                && authority.equals(that.authority)
                && members.equals(that.members);
    }

    @Override
    public int hashCode() {
        return Objects.hash(application, generation, revisions, authority, members);
    }
}
