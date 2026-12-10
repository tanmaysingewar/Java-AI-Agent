# Java AI Agent

[AgentCli.java](src/main/java/AgentCli.java) is a terminal agent that chats with Gemini through OpenRouter. Gemini can request three tools, and Java runs them locally in `playground/`. The structure follows Amp’s [How to Build an Agent](https://ampcode.com/notes/how-to-build-an-agent).

## Run it

1. Open the project folder in VS Code with Java support and a Java 17 or later JDK.
2. Set `OPENROUTER_API_KEY` in the project’s local `.env` file or in the environment that launches the app.
3. Open **Run and Debug**, select **Run Java AI Agent**, and press the green play button.

### Example run

```text
Java AI Agent (use '/quit' or Ctrl+C to quit)

You: Create hello.txt containing exactly "Hello from Java".

tool: edit_file({"path":"hello.txt","old_str":"","new_str":"Hello from Java"})

Gemini: Created `playground/hello.txt` with the text "Hello from Java".

You: /quit
```

## Walk through the code

### 1. Set up the session

In [`main()`](src/main/java/AgentCli.java#L23), Java loads the API key, creates `playground/`, and initializes two JSON arrays.

- `messages` holds the conversation. It starts with a system message that tells Gemini how to describe tool use and where tool paths point.
- `tools` holds the descriptions and argument schemas for `read_file`, `list_files`, and `edit_file`. [`addTool()`](src/main/java/AgentCli.java#L87) builds these schemas so Gemini knows which arguments it can supply.

### 2. Read a prompt and call Gemini

When `readUserInput` is `true`, [the loop](src/main/java/AgentCli.java#L44) waits for a line from `Scanner` and appends it to `messages` with `role: "user"`.

[`callModel()`](src/main/java/AgentCli.java#L105) sends the model name, the entire `messages` array, and the `tools` schemas to OpenRouter’s Chat Completions endpoint. It takes the assistant message from `choices[0].message` and returns it to the loop. The loop saves that whole message and prints any text it contains.

### 3. Run the requested tool in Java

Gemini asks for a tool by including a `tool_calls` array in its assistant message. Each call includes an ID, a function name, and arguments. OpenRouter represents the arguments as a string containing JSON, so [`runTool()`](src/main/java/AgentCli.java#L128) parses that string before reading fields such as `path`.

| Tool | What Java does |
| --- | --- |
| `read_file` | Reads a text file and returns its contents. |
| `list_files` | Walks a directory and returns paths relative to `playground/`. The default is the root of `playground/`. |
| `edit_file` | Creates a new file when `old_str` is empty. Otherwise, it replaces exactly one match of `old_str` with `new_str`. |

[`resolvePath()`](src/main/java/AgentCli.java#L158) rejects absolute paths, paths that escape `playground/`, and symbolic links in the requested path. When a tool raises a handled file or argument error, `runTool()` returns the error as text for Gemini to interpret.

### 4. Send the tool result back on the next loop pass

This is the part that turns local file operations into a conversation with Gemini. For each tool request, [the loop](src/main/java/AgentCli.java#L67) appends a new message with `role: "tool"`. Its `tool_call_id` comes from the original request. Its `content` is the string returned by `runTool()`.

```mermaid
flowchart TD
    prompt["Read input at You:"] --> send["Send messages to Gemini"]
    send --> response{"Did Gemini request a tool?"}
    response -->|Yes| run["Java runs the tool"]
    run --> append["Append the result with the matching tool_call_id"]
    append -->|Skip the next prompt| send
    response -->|No| next["Wait at the next You: prompt"]
```

```java
JsonNode calls = assistant.path("tool_calls");
for (JsonNode call : calls) {
    messages.addObject()
            .put("role", "tool")
            .put("tool_call_id", call.path("id").asText())
            .put("content", runTool(call));
}
readUserInput = calls.isEmpty();
```

Appending the message changes the local JSON array. The network call happens when the loop reaches `callModel()` again. Because `calls` contained a tool request, `readUserInput` is now `false`, so the loop skips the terminal prompt and sends the updated array immediately.

For example, suppose you ask Gemini to read `hello.txt`, and the file contains `Hello from Java`. The next request’s `messages` array contains entries like these, in this order. The system message is shortened here.

```json
[
  {
    "role": "system",
    "content": "Tool paths are relative to playground/."
  },
  {
    "role": "user",
    "content": "Read hello.txt."
  },
  {
    "role": "assistant",
    "content": null,
    "tool_calls": [
      {
        "id": "call_123",
        "type": "function",
        "function": {
          "name": "read_file",
          "arguments": "{\"path\":\"hello.txt\"}"
        }
      }
    ]
  },
  {
    "role": "tool",
    "tool_call_id": "call_123",
    "content": "Hello from Java"
  }
]
```

The assistant message shows what Gemini asked Java to do. The tool message supplies what happened. The matching ID lets Gemini pair the two, even if it requested several tools at once. [OpenRouter tool-calling format](https://openrouter.ai/docs/guides/features/tool-calling)

### 5. Wait for the next user prompt

Gemini can use the result to answer or request another tool. When its response contains no tool calls, `calls.isEmpty()` is `true`, and the next pass waits at `You:`. The conversation array lives outside the loop, so a follow-up such as “What did the file say?” includes the earlier prompt, tool request, tool result, and answer. Quitting the process clears that in-memory history.
