(ns hyperphor.ellum.core
  (:require [hyperphor.ellum.providers.openai :as openai]
            [hyperphor.ellum.providers.anthropic :as anthropic]
            [hyperphor.ellum.chat :as chat]
            [hyperphor.ellum.tools :as tools]
            [hyperphor.ellum.schema :as schema]
            [hyperphor.ellum.util :as util]
            [clojure.string :as str]
            [environ.core :as env]))

;;; Provider dispatch

(defmulti -complete :provider)

(defmethod -complete :openai [req]
  (openai/complete req))

(defmethod -complete :anthropic [req]
  (anthropic/complete req))

(defmethod -complete :default [req]
  (throw (ex-info (str "Unknown provider: " (:provider req))
                  {:req req})))

(defmulti -complete-stream :provider)

(defmethod -complete-stream :openai [req]
  (openai/complete-stream req))

(defmethod -complete-stream :anthropic [req]
  (anthropic/complete-stream req))

(defmulti -list-models identity)

(defmethod -list-models :openai [_]
  (openai/normalize-models (openai/list-models)))

(defmethod -list-models :anthropic [_]
  (anthropic/normalize-models (anthropic/list-models)))

(defmethod -list-models :default [provider]
  (throw (ex-info (str "Unknown provider: " provider)
                  {:provider provider})))

(defmulti -key-status :provider)

(defmethod -key-status :anthropic [{:keys [model]}]
  (apply anthropic/rate-limit-status (when model [:model model])))

(defmethod -key-status :default [req]
  (throw (ex-info (str "key-status not implemented for provider: " (:provider req))
                  {:req req})))

;;; Custom providers — a named, reusable customization of a base provider
;;; (extra system prompt, MCP servers, default model, ...), registered once
;;; and then usable as a plain :provider value everywhere. See design/mcp.md
;;; "Redesign" for the motivating use case.

(defonce ^:private custom-providers (atom {}))

(def ^:private endpoint-keys
  "make-source options that point an :openai source at another OpenAI-compatible service."
  [:base-url :api-key :api-key-env :headers])

(defn make-source
  "Register a customized LLM provider derived from `:base-provider` (eg
  :anthropic or :openai), with any of these baked in:
    :keyword       - the provider keyword to register as (default: an
                     auto-generated keyword, so the returned value alone is
                     always usable even if you don't name one)
    :system-prompt - used as :system when a call doesn't specify its own
    :mcp-servers   - prepended to any :mcp-servers a call also specifies
    :default-model - used as :model when a call doesn't specify its own
    :vector-store-ids - (:openai) prepended to any a call specifies; enables
                     RAG via the Responses API file_search tool
    :max-num-results  - (:openai) file_search result cap, unless the call sets one
    :base-url      - (:openai) send requests to this OpenAI-compatible service
                     instead of OpenAI (Gemini, OpenRouter, LiteLLM, Ollama, ...).
                     Such a source needs a model: give :default-model, or every
                     call must pass :model (OpenAI's default model is not sent
                     to another service)
    :api-key-env   - (:openai) environ keyword, or vector of them tried in order,
                     naming where that service's key lives, eg :gemini-api-key
    :api-key       - (:openai) the key itself; prefer :api-key-env, since a key
                     in a map is easy to log
    :headers       - (:openai) extra HTTP headers for that service
  Only the chat-completions path is meant to work against another service
  (complete, complete-stream, list-models, query, run-agent, chat); the
  Responses API, files and vector stores are OpenAI's.

  Returns the provider keyword. Use it (or, equivalently, the :keyword you
  gave) as :provider anywhere a provider is accepted — core/complete,
  core/query, chat/make-chat, etc."
  [{:keys [base-provider] custom-keyword :keyword :as config}]
  (when-not base-provider
    (throw (ex-info "make-source requires :base-provider" {:config config})))
  (when (and (not= base-provider :openai) (seq (select-keys config endpoint-keys)))
    (throw (ex-info (str "make-source: " (pr-str (vec (keys (select-keys config endpoint-keys))))
                         " are only supported with :base-provider :openai, not " (pr-str base-provider))
                    {:config (dissoc config :api-key)})))
  (let [kw (or custom-keyword (keyword (str (gensym "custom-provider-"))))]
    (swap! custom-providers assoc kw (dissoc config :keyword))
    kw))

(defn- custom-provider-config [provider]
  (get @custom-providers provider))

(defn- resolve-provider
  "The real provider keyword behind `provider` — itself, unless it's a
  custom source registered via make-source, in which case its :base-provider."
  [provider]
  (get-in @custom-providers [provider :base-provider] provider))

(defn- apply-custom-provider
  "If req's :provider is a registered custom source, rewrite req to use its
  :base-provider with its registered settings folded in (only where req doesn't
  specify its own, except :mcp-servers/:vector-store-ids which prepend).
  Otherwise req unchanged."
  [req]
  (if-let [{:keys [base-provider system-prompt mcp-servers default-model
                   vector-store-ids max-num-results] :as config}
           (custom-provider-config (:provider req))]
    (let [endpoint (not-empty (select-keys config endpoint-keys))]
      (cond-> (assoc req :provider base-provider)
        (and system-prompt (not (:system req))) (assoc :system system-prompt)
        mcp-servers (assoc :mcp-servers (into (vec mcp-servers) (:mcp-servers req)))
        vector-store-ids (assoc :vector-store-ids (into (vec vector-store-ids) (:vector-store-ids req)))
        (and max-num-results (not (:max-num-results req))) (assoc :max-num-results max-num-results)
        (and default-model (not (:model req))) (assoc :model default-model)
        (and endpoint (not (:endpoint req))) (assoc :endpoint endpoint)))
    req))

(defn- prepare
  "apply-custom-provider, then refuse a request headed for another OpenAI-compatible
  service without a :model: the :openai default model would be sent to a service that
  doesn't have it, and the error that comes back says nothing about why."
  [req]
  (let [prepared (apply-custom-provider req)]
    (when (and (:base-url (:endpoint prepared)) (not (:model prepared)))
      (throw (ex-info (str "No :model for provider " (pr-str (:provider req)) ", which sends requests to "
                           (:base-url (:endpoint prepared)) ". Pass :model, or register the source with :default-model.")
                      {:provider (:provider req) :base-url (:base-url (:endpoint prepared))})))
    prepared))

;; Gemini speaks the OpenAI chat-completions protocol at this URL, so it is an :openai source with
;; a different base URL and key. No default model: Google retires and renames them, and a name
;; baked in here would go stale. Pass :model, or re-register with make-source to give a :default-model.
;; The key is read from GEMINI_API_KEY, or else GOOGLE_API_KEY.
(make-source {:keyword :gemini
              :base-provider :openai
              :base-url "https://generativelanguage.googleapis.com/v1beta/openai"
              :api-key-env [:gemini-api-key :google-api-key]})

;;; Public API

(defn complete
  "Call the LLM and return a normalized response map.

  Request keys:
    :provider   - :openai or :anthropic (required)
    :model      - model string (optional, defaults to provider's default)
    :messages   - vector of {:role :user/:assistant, :content \"...\"} (required)
    :system     - system prompt string (optional)
    :tools      - vector of tool defs {:name :description :parameters :fn} (optional)
    :mcp-servers - seq of {:name :url :authorization-token} (optional, :anthropic
                  only) — calls tools on a remote MCP server via Anthropic's
                  MCP connector (beta); see design/mcp.md
    :vector-store-ids - seq of OpenAI vector store ids (optional, :openai only) —
                  RAG via the Responses API file_search tool; also
                  :max-num-results, :include-search-results, :previous-response-id
    :max-tokens - max tokens in response (default 4096)
    :server-tools - (:anthropic) raw server tool specs, e.g. anthropic/web-search
    :api-key :timeout (ms) :on-round - (:anthropic) see anthropic/complete

  Response keys:
    :content    - string text of response (nil if only tool calls)
    :tool-calls - vector of {:id :name :arguments} (nil if no tool calls)
    :mcp-tool-uses - vector of {:id :name :arguments :server} (:anthropic only;
                  nil if no MCP connector tools were called)
    :mcp-tool-results - vector of {:tool-use-id :content :error?} (:anthropic only)
    :citations  - vector of {:file-id :filename} (:openai with :vector-store-ids);
                  also :file-search-results and :response-id
    :stop-reason - :stop :tool-calls :length :content-filter
    :usage      - {:input-tokens N :output-tokens N}
    :raw        - original provider response

  :provider may also be a custom source registered via make-source."
  [req]
  (-complete (prepare req)))

(defn complete-stream
  "Like complete but streams SSE events as a lazy seq."
  [req]
  (-complete-stream (prepare req)))

(def ^:private non-chat-model
  "Words in a model id that mark it as something other than a text chat model."
  (re-pattern (str "(?i)embed|whisper|tts|transcribe|audio|realtime|(^|-)live(-|$)|translate"   ; speech
                   "|dall-e|image|imagen|banana|veo|sora|lyria|genie"                      ; pictures, video, music, worlds
                   "|moderation|computer-use|robotics|deep-research|antigravity|aqa"       ; neither chat nor plain text
                   "|^davinci|^babbage")))                                                 ; legacy completions

(defn chat-model?
  "False when a model's id marks it as something `complete` can't usefully call: embeddings,
  speech, images, video, moderation, legacy completions. Judged from the name alone, since no
  provider's /models says what a model does; an unfamiliar name counts as a chat model."
  [id]
  (not (re-find non-chat-model (str id))))

(def providers [:anthropic :openai :gemini])

(defn list-providers
  []
  providers)

;;; Memoized, although maybe not always right thing. 
(def -list-models-memoized (memoize -list-models))

(defn list-models
  "List available models for a provider (:openai or :anthropic, or a custom
  source registered via make-source, eg :gemini).
  Returns a vector of {:id :created :raw} (:name also present for :anthropic), sorted by :id.
  opts:
    :chat-only? - keep only models that pass `chat-model?`
  Throws if the provider's key isn't set or the provider refuses the request; the message says which."
  ([provider] (list-models provider {}))
  ([provider {:keys [chat-only?]}]
   (let [models (if-let [endpoint (not-empty (select-keys (custom-provider-config provider) endpoint-keys))]
                  (openai/normalize-models (openai/list-models endpoint))
                  (-list-models-memoized (resolve-provider provider)))]
     (->> models
          (filter #(or (not chat-only?) (chat-model? (:id %))))
          (sort-by :id)
          vec))))

;;; This was defined by CC for Birdbrain
(defn list-models-ui
  [provider]
  (try
    {:models (mapv :id (list-models provider {:chat-only? true}))
     :source "provider"}
    (catch Exception e
      {:models []
       :source "unavailable"
       :note (str "Could not list " (name provider) " models: " (ex-message e))})))


(defn- env-var-name [k]
  (-> (name k) str/upper-case (str/replace "-" "_")))

(defn key-env-vars
  "The environment variables a provider's API key is read from, in the order tried,
  eg [\"GEMINI_API_KEY\" \"GOOGLE_API_KEY\"] for :gemini. Empty if the source carries its own key."
  [provider]
  (let [{:keys [api-key api-key-env]} (custom-provider-config provider)]
    (cond
      api-key []
      api-key-env (mapv env-var-name (if (sequential? api-key-env) api-key-env [api-key-env]))
      :else (case (resolve-provider provider)
              :anthropic ["ANTHROPIC_API_KEY"]
              :openai ["OPENAI_API_KEY"]
              []))))

(defn has-key?
  "True if an API key for provider is configured."
  [provider]
  (boolean (or (:api-key (custom-provider-config provider))
               (some #(not (str/blank? (env/env (keyword (str/lower-case (str/replace % "_" "-"))))))
                     (key-env-vars provider)))))

(def ^:private model-prefixes
  "Model name prefixes that say which provider serves the model."
  [[#"^claude-" :anthropic]
   [#"^(gpt-|chatgpt-|o\d)" :openai]
   [#"^(gemini-|gemma-)" :gemini]])

(defn infer-provider
  "The provider a model id's name says it belongs to (claude-, gpt- or o1..., gemini-
  or gemma-), or nil."
  [model]
  (some (fn [[re p]] (when (re-find re (name model)) p)) model-prefixes))

(defn resolve-model
  "{:provider :model} for a model given by id alone (keyword or string), or as a map
  with :model and maybe :provider. The provider comes from the name (infer-provider),
  or else is the first provider with a key that lists the model. Throws if neither
  finds one."
  [thing]
  (let [{:keys [provider model]} (if (map? thing) thing {:model thing})
        id (name model)]
    (cond
      provider {:provider (keyword provider) :model id}
      (infer-provider id) {:provider (infer-provider id) :model id}
      :else (or (some (fn [p]
                        (when (and (has-key? p)
                                   (some #{id} (map :id (try (list-models p) (catch Exception _ [])))))
                          {:provider p :model id}))
                      providers)
                (throw (ex-info (str "Can't tell which provider serves " id
                                     "; give it as {:provider ... :model ...}")
                                {:model id}))))))

(defn key-status
  "Get the current rate-limit standing for a provider's API key.
  req: {:provider :anthropic :model \"...\"} (:model optional).
  Currently implemented for :anthropic only — makes a minimal request and
  returns the provider's rate-limit response headers as
  {:requests {:limit :remaining :reset} :tokens {...} :input-tokens {...} :output-tokens {...}}.

  Full billing/cost data requires an Anthropic Admin API key
  (ANTHROPIC_ADMIN_API_KEY, distinct from a standard API key) — see
  hyperphor.ellum.providers.anthropic/usage-report and /cost-report."
  [req]
  (-key-status (apply-custom-provider req)))

(defn- ensure-content
  "Return the :content of a normalized response, or throw an informative error
  if the provider returned none — e.g. a refusal (:stop-reason :refusal, with
  :refusal text on OpenAI) or a content filter."
  [response]
  (or (:content response)
      (throw (ex-info (str "LLM call returned no content (stop-reason: "
                           (:stop-reason response)
                           ")"
                           (when (:refusal response)
                             (str "Refusal: " (:refusal response))))
                      {:response response}))))

(defn query
  "Convenience: single-turn user query, returns text content string.
  provider can be :openai, :anthropic, or a custom source from make-source.
  Throws if the provider returns no content (e.g. a refusal or content filter).
  Options (:model :system :max-tokens :tools, and any other request key) go into the request."
  [provider text & {:as opts}]
  (-> (complete (merge (into {} (remove (comp nil? val)) opts)
                       {:provider provider
                        :messages [{:role :user :content text}]}))
      ensure-content))

;;; Agentic loop — run tool calls until :stop

(defn run-agent
  "Run a provider call with tools, automatically executing tool calls in a loop
  until the model reaches a :stop reason.

  req should include :provider :messages :tools (and optionally :system :model :max-tokens).
  max-iterations defaults to 10 to prevent infinite loops.

  Returns the final normalized response."
  [req & {:keys [max-iterations on-tool-call]
          :or {max-iterations 10}}]
  (loop [req req
         iterations 0]
    (when (>= iterations max-iterations)
      (throw (ex-info "Agent loop exceeded max iterations"
                      {:iterations iterations})))
    (let [response (complete req)
          provider (resolve-provider (:provider req))
          tool-defs (:tools req)]
      (if (= :tool-calls (:stop-reason response))
        (let [_ (when on-tool-call (on-tool-call (:tool-calls response)))
              assistant-msg (chat/assistant-message-from-response response)
              result-msgs (chat/handle-tool-calls provider tool-defs response)
              updated-messages (concat (:messages req) [assistant-msg] result-msgs)]
          (recur (assoc req :messages (vec updated-messages))
                 (inc iterations)))
        response))))

;;; Chat session API

(defn chat
  "Create a stateful chat session. Returns a map with :send! and :history functions.

  Options: :provider :model :system :tools :max-tokens"
  [& [opts]]
  (let [state (chat/make-chat opts)]
    {:send! (fn [text]
              (chat/add-message! state {:role :user :content text})
              (let [req (merge (chat/chat-config state)
                               {:messages (chat/messages state)})
                    response (if (:tools (chat/chat-config state))
                               (run-agent req)
                               (complete req))
                    assistant-msg (chat/assistant-message-from-response response)]
                (chat/add-message! state assistant-msg)
                response))
     :history (fn [] (chat/messages state))
     :clear! (fn [] (chat/clear! state))
     :state state}))

;;; Re-export utilities

(def extract-code util/extract-code)
(def extract-json util/extract-json)
(def read-json-safe util/read-json-safe)

;;; Schema helpers

(def object-schema schema/object-schema)
(def array-schema schema/array-schema)
(def string-schema schema/string-schema)
(def number-schema schema/number-schema)

;;; Tool helpers

(def make-tool tools/make-tool)

;;; Structured output

(defn query-json
  "Run a query and attempt to parse the response as JSON.
  Returns [parsed-json remaining-text] or nil."
  [provider text & {:as opts}]
  (-> (apply query provider text (mapcat identity opts))
      util/extract-json))

(defn query-structured
  "Run a query with a JSON schema and return the parsed, coerced result.
  For OpenAI, uses native structured output (response_format).
  For Anthropic, instructs via system prompt and parses JSON from response.
  provider may also be a custom source registered via make-source, branching
  per its :base-provider."
  [provider text schema-name json-schema & {:keys [model system max-tokens]}]
  (case (resolve-provider provider)
    :openai
    (-> (complete (cond-> {:provider provider
                           :messages [{:role :user :content text}]
                           :response-format (schema/openai-json-schema-format schema-name json-schema)}
                    model (assoc :model model)
                    system (assoc :system system)
                    max-tokens (assoc :max-tokens max-tokens)))
        ensure-content
        util/read-json-safe)
    :anthropic
    (let [schema-instruction (str "\nRespond with a single JSON object matching this schema:\n"
                                  (pr-str json-schema)
                                  "\nDo not include explanation, only the JSON object.")
          sys (str (or system "") schema-instruction)]
      (-> (complete (cond-> {:provider provider
                             :messages [{:role :user :content text}]
                             :system sys}
                      model (assoc :model model)
                      max-tokens (assoc :max-tokens max-tokens)))
          ensure-content
          util/extract-and-parse))))



