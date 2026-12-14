# What is ellum?

a unified, multi-provider LLM client library supporting chat, tool calling, and structured schema output. A cure for the deep LLM blues. 



# Examples

see usage.clj

# Notes

## Other OpenAI-compatible services (Gemini, OpenRouter, Ollama, ...)

Many services speak OpenAI's chat-completions protocol at a different URL with a different key. Point an
`:openai` source at one with `core/make-source`:

```clojure
(def local (core/make-source {:base-provider :openai
                              :base-url "http://localhost:11434/v1"
                              :api-key-env :ollama-key        ; environ keyword, or a vector tried in order
                              :default-model "llama3"}))
(core/query local "hello")
```

`:gemini` is registered already. Set `GEMINI_API_KEY` (or `GOOGLE_API_KEY`) and pass a model:

```clojure
(core/query :gemini "hello" :model "<a Gemini model name>")
(core/list-models :gemini)
(core/list-models :gemini {:chat-only? true})   ; drops embedding, speech, image, video and similar models
```

- There is no default model for `:gemini`, and a source with a `:base-url` and no `:default-model` refuses a call
  without `:model`; OpenAI's default model is never sent to another service.
- `:api-key` (the key itself) and `:headers` are also accepted. Prefer `:api-key-env`: a key in a map is easy to log.
- `:endpoint {:base-url ... :api-key-env ...}` on a single request does the same without registering a source.
- Only the chat-completions path is meant to work (`complete`, `complete-stream`, `list-models`, `query`, `run-agent`,
  `chat`). The Responses API, files and vector stores are OpenAI's. Whether structured output and tool calling
  work depends on the service's compatibility layer.

# History 
0.1.0 translated from Ellmer
0.1.2  use as library in alzabo, pici/okc
0.1.3 Renamed to Ellum
0.1.7  Anthropic server tools (web search/fetch), pause_turn resumption, per-call :api-key :timeout :on-round
0.1.8  other OpenAI-compatible services: :base-url :api-key-env :headers on make-source, per-request :endpoint, built-in :gemini;
       HTTP errors carry the provider's message; list-models :chat-only?, every Anthropic page; key-env-vars, has-key?;
       max_completion_tokens always sent to OpenAI
