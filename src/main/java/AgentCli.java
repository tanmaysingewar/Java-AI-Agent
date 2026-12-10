import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.Properties;
import java.util.Scanner;

/** A terminal agent that uses Gemini to read, list, and edit files in playground/. */
public class AgentCli {
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final HttpClient HTTP = HttpClient.newHttpClient();
    private static final Path ROOT = Path.of("playground").toAbsolutePath().normalize();

    public static void main(String[] args) throws IOException, InterruptedException {
        String apiKey = readApiKey();
        if (Files.isSymbolicLink(ROOT)) {
            throw new IOException("playground must be a real directory.");
        }
        Files.createDirectories(ROOT);
        // Keep one transcript for the session and send it with every model request.
        ArrayNode messages = JSON.createArrayNode();
        messages.addObject().put("role", "system").put("content",
                "When calling a tool, briefly tell the user what you are about to do in the same "
                        + "reply as the tool call. Tool paths are relative to playground/. "
                        + "Give paths from the project folder when showing commands to the user.");
        // These schemas tell Gemini which tools it can request and what arguments to send.
        ArrayNode tools = JSON.createArrayNode();
        addTool(tools, "read_file", "Read a text file.", true);
        addTool(tools, "list_files", "List files recursively. Omit path to list the root.", false);
        addTool(tools, "edit_file", "Replace one exact match. Use an empty old_str to create a new file.",
                true, "old_str", "new_str");

        System.out.println("Java AI Agent (use '/quit' or Ctrl+C to quit)");
        // One user turn can span several passes through this loop.
        boolean readUserInput = true;
        try (Scanner scanner = new Scanner(System.in)) {
            while (true) {
                if (readUserInput) {
                    System.out.print("\n" + label("34", "You:") + " ");
                    if (!scanner.hasNextLine()) {
                        return;
                    }
                    String input = scanner.nextLine();
                    if (input.equals("/quit")) {
                        return;
                    }
                    messages.addObject().put("role", "user").put("content", input);
                }

                JsonNode assistant = callModel(apiKey, messages, tools);
                // Save the whole assistant message so Gemini can see its original tool requests.
                messages.add(assistant);
                String content = assistant.path("content").asText("");
                if (!content.isBlank()) {
                    System.out.println("\n" + label("33", "Gemini:") + " " + content.strip());
                }

                JsonNode calls = assistant.path("tool_calls");
                for (JsonNode call : calls) {
                    // The call ID links Java's result to the matching assistant request.
                    messages.addObject()
                            .put("role", "tool")
                            .put("tool_call_id", call.path("id").asText())
                            .put("content", runTool(call));
                }
                // When tools ran, send their results to Gemini before reading another prompt.
                readUserInput = calls.isEmpty();
            }
        }
    }

    private static String label(String color, String text) {
        // Use ANSI colors in an interactive terminal and plain text when output is redirected.
        return System.console() == null ? text : "\u001b[" + color + "m" + text + "\u001b[0m";
    }

    /** Register a tool with a path and any additional required string arguments. */
    private static void addTool(ArrayNode tools, String name, String description,
                                boolean pathRequired, String... extraFields) {
        ObjectNode function = tools.addObject().put("type", "function").putObject("function");
        function.put("name", name).put("description", description);
        ObjectNode parameters = function.putObject("parameters").put("type", "object");
        ObjectNode properties = parameters.putObject("properties");
        ArrayNode required = parameters.putArray("required");
        properties.putObject("path").put("type", "string");
        if (pathRequired) {
            required.add("path");
        }
        for (String field : extraFields) {
            properties.putObject(field).put("type", "string");
            required.add(field);
        }
    }

    /** Send one chat completion request and return its assistant message. */
    private static JsonNode callModel(String apiKey, ArrayNode messages, ArrayNode tools)
            throws IOException, InterruptedException {
        ObjectNode body = JSON.createObjectNode().put("model", "google/gemini-3.1-flash-lite");
        body.set("messages", messages);
        body.set("tools", tools);
        HttpRequest request = HttpRequest.newBuilder(
                        URI.create("https://openrouter.ai/api/v1/chat/completions"))
                .header("Authorization", "Bearer " + apiKey)
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(body.toString()))
                .build();
        HttpResponse<String> response = HTTP.send(request, HttpResponse.BodyHandlers.ofString());
        if (response.statusCode() != 200) {
            throw new IOException("OpenRouter HTTP " + response.statusCode() + ": " + response.body());
        }
        JsonNode message = JSON.readTree(response.body()).at("/choices/0/message");
        if (!message.isObject()) {
            throw new IOException("OpenRouter returned no assistant message.");
        }
        return message;
    }

    /** Execute the requested tool locally and return the text Gemini will receive. */
    private static String runTool(JsonNode call) {
        JsonNode function = call.path("function");
        String name = function.path("name").asText();
        try {
            // OpenRouter sends function arguments as a string containing JSON.
            JsonNode input = JSON.readTree(function.path("arguments").asText());
            System.out.println("\n" + label("32", "tool:") + " " + name + "(" + input + ")");
            return switch (name) {
                case "read_file" -> Files.readString(resolvePath(text(input, "path")));
                case "list_files" -> listFiles(resolvePath(input.path("path").asText(".")));
                case "edit_file" -> editFile(resolvePath(text(input, "path")),
                        text(input, "old_str"), text(input, "new_str"));
                default -> "Error: unknown tool " + name;
            };
        } catch (IOException | IllegalArgumentException error) {
            // Return errors as tool results so Gemini can explain the failure or correct its request.
            return "Error: " + error.getMessage();
        }
    }

    /** Validate a required string argument before passing it to a file operation. */
    private static String text(JsonNode input, String field) {
        JsonNode value = input.path(field);
        if (!value.isTextual()) {
            throw new IllegalArgumentException(field + " must be a string.");
        }
        return value.textValue();
    }

    /** Resolve a tool path relative to playground and reject paths that leave it. */
    private static Path resolvePath(String input) throws IOException {
        Path relative = Path.of(input);
        Path path = ROOT.resolve(relative).normalize();
        if (relative.isAbsolute() || !path.startsWith(ROOT)) {
            throw new IOException("Use a relative path inside playground.");
        }
        // Check parent directories too, since a symlink can point outside playground.
        for (Path current = path; current.startsWith(ROOT); current = current.getParent()) {
            if (Files.isSymbolicLink(current)) {
                throw new IOException("Symbolic links are unsupported.");
            }
            if (current.equals(ROOT)) {
                break;
            }
        }
        return path;
    }

    private static String listFiles(Path directory) throws IOException {
        if (!Files.isDirectory(directory)) {
            throw new IOException("Expected a directory.");
        }
        try (var paths = Files.walk(directory)) {
            // Return paths relative to playground so Gemini can use them in later tool calls.
            var names = paths.filter(path -> !path.equals(directory))
                    .map(path -> ROOT.relativize(path).toString())
                    .sorted()
                    .toList();
            return JSON.writeValueAsString(names);
        }
    }

    private static String editFile(Path path, String oldText, String newText) throws IOException {
        if (oldText.isEmpty()) {
            // An empty old_str requests a new file. CREATE_NEW protects existing files.
            Files.createDirectories(path.getParent());
            Files.writeString(path, newText, StandardOpenOption.CREATE_NEW);
            return "Created " + ROOT.relativize(path);
        }

        String content = Files.readString(path);
        // An exact, unique match identifies which part of the file to replace.
        int start = content.indexOf(oldText);
        if (start < 0 || content.indexOf(oldText, start + 1) >= 0) {
            throw new IOException("old_str must match exactly once.");
        }

        String updated = content.substring(0, start) + newText
                + content.substring(start + oldText.length());
        Files.writeString(path, updated);
        return "Edited " + ROOT.relativize(path);
    }

    private static String readApiKey() throws IOException {
        // Read .env inside Java to keep the key out of VS Code's printed launch command.
        Properties settings = new Properties();
        Path dotenv = Path.of(".env");
        if (Files.isRegularFile(dotenv)) {
            try (var reader = Files.newBufferedReader(dotenv)) {
                settings.load(reader);
            }
        }
        String key = settings.getProperty("OPENROUTER_API_KEY", "").strip();
        if (key.isEmpty()) {
            // Shell launches can supply the key even when there is no local .env file.
            key = System.getenv("OPENROUTER_API_KEY");
        }
        if (key == null || key.isBlank()) {
            throw new IOException("Set OPENROUTER_API_KEY in .env or your environment.");
        }
        return key;
    }
}
