package alang.api;

import alang.util.Json;
import java.util.Map;

/**
 * A `tool fn` of a program, as a model is told about it.
 *
 * @param name             the function's name
 * @param description      its doc comment, contract, return type and step bound
 * @param inputSchemaJson  the JSON Schema of its arguments, an object
 * @param outputSchemaJson the JSON Schema of its result, or null for a tool that returns nothing
 * @param maxSteps         the most steps one call can take, whatever its arguments, as the checker bounds it
 *                         before any call: a {@link CallOptions#maxSteps} of at least this never stops a call;
 *                         -1 when a loop of the tool leaves it without a bound
 */
public record Tool(String name, String description, String inputSchemaJson, String outputSchemaJson, long maxSteps) {
    /** A tool whose cost is not known before a call. */
    public Tool(String name, String description, String inputSchemaJson, String outputSchemaJson) {
        this(name, description, inputSchemaJson, outputSchemaJson, -1);
    }

    /**
     * The definition in the shape of the Messages API's {@code tools}: name, description and input_schema, as
     * `alang tools` prints it (without the examples it adds from the tests).
     */
    public String toJson() {
        Map<String, Object> j = Json.obj("name", name, "description", description, "input_schema", Json.parse(inputSchemaJson));
        return Json.write(j);
    }
}
