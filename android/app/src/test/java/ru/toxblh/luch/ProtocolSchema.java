// SPDX-License-Identifier: GPL-3.0-or-later
package ru.toxblh.luch;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.networknt.schema.JsonSchema;
import com.networknt.schema.JsonSchemaFactory;
import com.networknt.schema.SchemaLocation;
import com.networknt.schema.SpecVersion;
import com.networknt.schema.ValidationMessage;

import java.io.File;
import java.io.IOException;
import java.util.ArrayList;
import java.util.List;

/** The protocol's JSON Schemas (protocol/schema at the top of this repository) for the JVM tests. */
final class ProtocolSchema {
    static final String BASE = "https://luch.altlinux.team/protocol/schema/";
    /** protocol/ from android/app, where Gradle runs the tests. */
    static final File DIR = new File("../../protocol").getAbsoluteFile();
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final JsonSchemaFactory FACTORY = JsonSchemaFactory.getInstance(SpecVersion.VersionFlag.V202012,
            b -> b.schemaMappers(m -> m.mapPrefix(BASE, new File(DIR, "schema").toURI().toString())));

    private ProtocolSchema() {
    }

    /** What is wrong with {@code json} as a {@code message} ("welcome"); empty when it validates. */
    static List<String> errors(String message, String json) throws IOException {
        JsonSchema schema = FACTORY.getSchema(SchemaLocation.of(BASE + message + ".json"));
        List<String> out = new ArrayList<>();
        for (ValidationMessage m : schema.validate(JSON.readTree(json))) out.add(m.getMessage());
        return out;
    }

    static JsonNode read(File f) throws IOException {
        return JSON.readTree(f);
    }
}
