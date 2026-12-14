(ns hyperphor.ellum.providers.openai
  (:require [hato.client :as client]
            [clojure.data.json :as json]
            [environ.core :as env]
            [clojure.string :as str]
            [clojure.java.io :as io]
            [hyperphor.ellum.util :as util]))

(def default-model "gpt-4.1")
(def base-url "https://api.openai.com/v1")

;;; Other OpenAI-compatible services
;;;
;;; Many services (Gemini, OpenRouter, LiteLLM, Ollama, vLLM, ...) speak the OpenAI chat-completions
;;; protocol at a different URL with a different key. `*endpoint*` points this namespace at one of
;;; them. It is bound by the entry points below from an `:endpoint` key on the request, so callers
;;; pass data and never touch the binding; `core/make-source` builds the `:endpoint` for a named source.
;;;
;;; Only the chat-completions path (`complete`, `complete-stream`, `list-models`) is meant to work
;;; against another service. The Responses API, files and vector stores are OpenAI's own.

(def ^:dynamic *endpoint*
  "nil means OpenAI itself. Otherwise a map, every key optional except that something must supply a key:
    :base-url     - eg \"https://generativelanguage.googleapis.com/v1beta/openai\" (a trailing slash is ignored)
    :api-key-env  - an environ keyword, or a vector of them tried in order, eg :gemini-api-key
    :api-key      - the key itself. Prefer :api-key-env: a key in a request map is easy to log.
    :headers      - extra HTTP headers. OpenAI's \"OpenAI-Beta\" header is NOT sent to another endpoint."
  nil)

(defn current-base-url
  "The base URL in force, with any trailing slash removed."
  []
  (str/replace (or (:base-url *endpoint*) base-url) #"/+$" ""))

(defn- env-var-name [k]
  (-> (name k) str/upper-case (str/replace "-" "_")))

(defn api-key []
  (let [{:keys [api-key api-key-env]} *endpoint*]
    (cond
      api-key api-key
      api-key-env (let [ks (if (sequential? api-key-env) api-key-env [api-key-env])]
                    (or (some env/env ks)
                        (throw (ex-info (str (str/join " or " (map env-var-name ks)) " not set")
                                        {:endpoint (dissoc *endpoint* :api-key)}))))
      :else (or (env/env :openai-api-key)
                (throw (ex-info "OPENAI_API_KEY not set" {}))))))

(defn- auth-headers []
  (if *endpoint*
    (merge {"Authorization" (str "Bearer " (api-key))} (:headers *endpoint*))
    {"Authorization" (str "Bearer " (api-key))
     "OpenAI-Beta" "assistants=v2"}))

(defmacro ^:private with-endpoint
  "Run body with `*endpoint*` bound from the request's :endpoint, keeping an already-bound one if the request has none."
  [req & body]
  `(binding [*endpoint* (or (:endpoint ~req) *endpoint*)]
     ~@body))

(defn api-get
  [path params]
  (:body (util/request client/get (str (current-base-url) path)
                     {:query-params params
                      :headers (auth-headers)
                      :as :json})))

(defn api-post
  [path body]
  (:body (util/request client/post (str (current-base-url) path)
                      {:body (json/write-str body)
                       :content-type :application/json
                       :headers (auth-headers)
                       :as :json})))

(defn api-post-stream
  [path body]
  (:body (util/request client/post (str (current-base-url) path)
                      {:body (json/write-str body)
                       :content-type :application/json
                       :headers (auth-headers)
                       :as :stream})))

(defn list-models
  "Raw /models response. With an endpoint map, lists that service's models."
  ([] (api-get "/models" {}))
  ([endpoint] (with-endpoint {:endpoint endpoint} (list-models))))

(defn normalize-models
  "Convert a raw OpenAI /models list response to a vector of normalized model maps.
  Gemini's ids come back as \"models/gemini-...\"; the prefix is dropped, since :model wants the bare name."
  [response]
  (mapv (fn [m] {:id (str/replace (str (:id m)) #"^models/" "") :created (:created m) :raw m})
        (:data response)))

;;; Normalization

(defn- normalize-tool-call
  [{:keys [id type function]}]
  {:id id
   :name (:name function)
   :arguments (util/read-json-safe (:arguments function))})

(defn- normalize-stop-reason
  [finish-reason]
  (case finish-reason
    "stop" :stop
    "tool_calls" :tool-calls
    "length" :length
    "content_filter" :content-filter
    (keyword finish-reason)))

(defn normalize-response
  "Convert a raw OpenAI chat completions response to the ellum normalized format.
  A model refusal (message.refusal set, e.g. under structured outputs) is surfaced
  as :refusal with :stop-reason :refusal, since finish_reason alone doesn't signal it."
  [response]
  (let [choice (get-in response [:choices 0])
        message (:message choice)
        refusal (:refusal message)
        finish-reason (normalize-stop-reason (:finish_reason choice))
        tool-calls (some->> (:tool_calls message)
                            (mapv normalize-tool-call)
                            not-empty)]
    {:content (:content message)
     :refusal refusal
     :tool-calls tool-calls
     :stop-reason (if refusal :refusal finish-reason)
     :usage {:input-tokens (get-in response [:usage :prompt_tokens])
             :output-tokens (get-in response [:usage :completion_tokens])}
     :raw response}))

;;; Serialization for requests

(defn- serialize-tool
  [{:keys [name description parameters]}]
  {:type "function"
   :function {:name name
              :description description
              :parameters parameters}})

(defn- messages->openai
  "Convert normalized ellum messages to OpenAI format.
  ellum messages can have :role :user/:assistant/:tool/:system and :content.
  Tool result messages have :tool-call-id."
  [messages]
  (mapv (fn [msg]
          (cond-> {:role (name (:role msg))}
            (:content msg) (assoc :content (:content msg))
            (:tool-calls msg) (assoc :tool_calls
                                     (mapv (fn [tc]
                                             {:id (:id tc)
                                              :type "function"
                                              :function {:name (:name tc)
                                                         :arguments (json/write-str (:arguments tc))}})
                                           (:tool-calls msg)))
            (:tool-call-id msg) (assoc :tool_call_id (:tool-call-id msg))))
        messages))

;;; Main complete function

;; OpenAI deprecated `max_tokens` on chat completions for `max_completion_tokens`, which every one
;; of its chat models takes, and its reasoning models (o-series, gpt-5 and later) refuse `max_tokens`.
;; So OpenAI itself always gets `max_completion_tokens`. Other OpenAI-compatible services may only
;; know `max_tokens`, so they get that, unless the model is an OpenAI reasoning model being proxied.
(defn- reasoning-model? [model]
  (boolean (re-find #"^(o\d|gpt-[5-9]|gpt-\d\d)" (str model))))

(defn- max-tokens-key [req]
  (if (not (or (:endpoint req) *endpoint*))
    :max_completion_tokens
    (if (reasoning-model? (:model req)) :max_completion_tokens :max_tokens)))

(declare complete-responses complete-responses-stream)

(defn complete
  "Call OpenAI chat completions API, or the Responses API (see `complete-responses`)
  when :vector-store-ids is given.
  req keys: :model :messages :system :tools :max-tokens :response-format :vector-store-ids"
  [{:keys [model messages system tools max-tokens response-format vector-store-ids]
    :or {model default-model max-tokens 4096}
    :as req}]
  (if vector-store-ids
    (complete-responses req)
    (let [system-msg (when system [{:role "system" :content system}])
          all-messages (concat system-msg messages)
          body (cond-> {:model model
                        :messages (messages->openai all-messages)
                        (max-tokens-key (assoc req :model model)) max-tokens}
                 tools (assoc :tools (mapv serialize-tool tools))
                 response-format (assoc :response_format response-format))]
      (-> (with-endpoint req (api-post "/chat/completions" body))
          normalize-response))))

(defn complete-stream
  "Call OpenAI chat completions API with streaming. Returns lazy seq of parsed SSE events.
  With :vector-store-ids, streams the Responses API instead (different event shapes)."
  [{:keys [model messages system tools max-tokens vector-store-ids]
    :or {model default-model max-tokens 4096}
    :as req}]
  (if vector-store-ids
    (complete-responses-stream req)
    (let [system-msg (when system [{:role "system" :content system}])
          all-messages (concat system-msg messages)
          body (cond-> {:model model
                        :messages (messages->openai all-messages)
                        (max-tokens-key (assoc req :model model)) max-tokens
                        :stream true}
                 tools (assoc :tools (mapv serialize-tool tools)))]
      ;; the request is made eagerly inside the binding; only the parsing of the stream is lazy
      (util/parse-sse-stream (with-endpoint req (api-post-stream "/chat/completions" body))))))

;;; Responses API (newer OpenAI API)

(defn run-response
  "Call the OpenAI responses API (newer stateful API).
  Returns full response body."
  [input & [{:as params}]]
  (api-post "/responses"
            (merge {:model default-model :input input}
                   params)))

(defn get-response
  "Retrieve a response by id (eg to poll a :background request)."
  [response-id]
  (api-get (str "/responses/" response-id) {}))

(defn await-response
  "Poll a background response until it leaves queued/in_progress; returns the raw response."
  [response-id & {:keys [interval-ms timeout-ms] :or {interval-ms 2000 timeout-ms 600000}}]
  (let [deadline (+ (System/currentTimeMillis) timeout-ms)]
    (loop []
      (let [r (get-response response-id)]
        (cond (not (#{"queued" "in_progress"} (:status r))) r
              (> (System/currentTimeMillis) deadline)
              (throw (ex-info "Timed out waiting for response" {:response r}))
              :else (do (Thread/sleep interval-ms) (recur)))))))

;;; Responses API as an ellum provider: file_search (RAG over vector stores),
;;; function tools, structured output, multi-turn via full message history.

(defn- message->responses-items
  "Convert one ellum message to a seq of Responses API input items."
  [{:keys [role content tool-calls tool-call-id]}]
  (if (= :tool (keyword role))
    [{:type "function_call_output" :call_id tool-call-id :output content}]
    (concat
     (when content [{:role (name role) :content content}])
     (for [tc tool-calls]
       {:type "function_call" :call_id (:id tc) :name (:name tc)
        :arguments (json/write-str (:arguments tc))}))))

(defn- serialize-responses-tool
  [{:keys [name description parameters]}]
  {:type "function" :name name :description description :parameters parameters})

(defn- file-search-tool
  [vector-store-ids max-num-results]
  (cond-> {:type "file_search" :vector_store_ids (vec vector-store-ids)}
    max-num-results (assoc :max_num_results max-num-results)))

;; Chat-completions response_format {:type "json_schema" :json_schema {...}}
;; becomes Responses text.format {:type "json_schema" :name :schema :strict}.
(defn- response-format->text-format
  [{:keys [type json_schema] :as response-format}]
  (if (= type "json_schema")
    {:format (merge {:type "json_schema"} json_schema)}
    {:format response-format}))

(defn responses-request-body
  "Build a Responses API request body from an ellum request."
  [{:keys [model messages system tools max-tokens response-format
           vector-store-ids max-num-results include-search-results previous-response-id]
    :or {model default-model max-tokens 4096}}]
  (let [all-tools (concat (when vector-store-ids [(file-search-tool vector-store-ids max-num-results)])
                          (map serialize-responses-tool tools))]
    (cond-> {:model model
             :input (vec (mapcat message->responses-items messages))
             :max_output_tokens max-tokens}
      system (assoc :instructions system)
      (seq all-tools) (assoc :tools (vec all-tools))
      response-format (assoc :text (response-format->text-format response-format))
      include-search-results (assoc :include ["file_search_call.results"])
      previous-response-id (assoc :previous_response_id previous-response-id))))

(defn- responses-stop-reason
  [{:keys [status incomplete_details]} tool-calls]
  (case status
    "completed" (if tool-calls :tool-calls :stop)
    "incomplete" (case (:reason incomplete_details)
                   "max_output_tokens" :length
                   "content_filter" :content-filter
                   :incomplete)
    (keyword status)))

(defn normalize-responses-response
  "Convert a raw Responses API response to ellum's normalized format, plus
  :citations [{:file-id :filename}], :file-search-results, and :response-id."
  [response]
  (let [output (:output response)
        parts (->> output
                   (filter #(= "message" (:type %)))
                   (mapcat :content))
        text (->> parts (filter #(= "output_text" (:type %))) (map :text) not-empty)
        refusal (some #(when (= "refusal" (:type %)) (:refusal %)) parts)
        citations (->> parts
                       (mapcat :annotations)
                       (filter #(= "file_citation" (:type %)))
                       (map (fn [a] {:file-id (:file_id a) :filename (:filename a)}))
                       distinct
                       not-empty)
        tool-calls (->> output
                        (filter #(= "function_call" (:type %)))
                        (mapv (fn [{:keys [call_id name arguments]}]
                                {:id call_id :name name
                                 :arguments (util/read-json-safe arguments)}))
                        not-empty)
        search-results (->> output
                            (filter #(= "file_search_call" (:type %)))
                            (mapcat :results)
                            not-empty)]
    {:content (when text (str/join text))
     :refusal refusal
     :tool-calls tool-calls
     :citations citations
     :file-search-results search-results
     :response-id (:id response)
     :stop-reason (if refusal :refusal (responses-stop-reason response tool-calls))
     :usage {:input-tokens (get-in response [:usage :input_tokens])
             :output-tokens (get-in response [:usage :output_tokens])}
     :raw response}))

(defn complete-responses
  "Call the Responses API with an ellum request. Extra req keys:
  :vector-store-ids :max-num-results :include-search-results :previous-response-id"
  [req]
  (-> (with-endpoint req (api-post "/responses" (responses-request-body req)))
      normalize-responses-response))

(defn complete-responses-stream
  "Streaming `complete-responses`. Returns lazy seq of Responses SSE events
  (text arrives in events of :type \"response.output_text.delta\")."
  [req]
  (util/parse-sse-stream
   (with-endpoint req
     (api-post-stream "/responses" (assoc (responses-request-body req) :stream true)))))

(defn submit-response
  "Submit `req` as a :background Responses request; returns raw {:id :status ...}.
  Use `await-response` + `normalize-responses-response` to collect the result."
  [req]
  (with-endpoint req
    (api-post "/responses" (assoc (responses-request-body req) :background true))))

;;; Files

(defn- api-delete
  [path]
  (:body (util/request client/delete (str (current-base-url) path)
                        {:headers (auth-headers)
                         :as :json})))

(defn upload-file
  "Upload a local file (path or java.io.File) for use with vector stores. Returns raw file object."
  [file & {:keys [purpose] :or {purpose "assistants"}}]
  (:body (util/request client/post (str (current-base-url) "/files")
                      {:multipart [{:name "purpose" :content purpose}
                                   {:name "file" :content (io/file file)}]
                       :headers (auth-headers)
                       :as :json})))

(defn list-files []
  (:data (api-get "/files" {})))

(defn file-ids []
  (map :id (list-files)))

(defn get-file-content
  "Raw content of an uploaded file, as a string."
  [file-id]
  (:body (util/request client/get (str (current-base-url) "/files/" file-id "/content")
                     {:headers (auth-headers)
                      :as :string})))

(defn delete-file [file-id]
  (api-delete (str "/files/" file-id)))

;;; Vector stores

(defn create-vector-store
  "Create a vector store. params eg {:name \"docs\" :file_ids [...]}. Returns raw store object."
  [params]
  (api-post "/vector_stores" params))

(defn list-vector-stores []
  (:data (api-get "/vector_stores" {})))

(defn vector-store
  "Raw vector store object, including :status and :file_counts."
  [store-id]
  (api-get (str "/vector_stores/" store-id) {}))

(defn delete-vector-store [store-id]
  (api-delete (str "/vector_stores/" store-id)))

(defn vector-store-files [store-id]
  (:data (api-get (str "/vector_stores/" store-id "/files") {})))

(defn vector-store-add-file [store-id file-id]
  (api-post (str "/vector_stores/" store-id "/files") {:file_id file-id}))

(defn search-vector-store
  "Search a vector store directly (normally done implicitly by file_search). Returns raw results."
  [store-id query & [{:as params}]]
  (api-post (str "/vector_stores/" store-id "/search")
            (merge {:query query} params)))

(defn await-vector-store
  "Poll until a store's file ingestion is finished; returns the store object."
  [store-id & {:keys [interval-ms timeout-ms] :or {interval-ms 2000 timeout-ms 600000}}]
  (let [deadline (+ (System/currentTimeMillis) timeout-ms)]
    (loop []
      (let [s (vector-store store-id)]
        (cond (not= "in_progress" (:status s)) s
              (> (System/currentTimeMillis) deadline)
              (throw (ex-info "Timed out waiting for vector store" {:store s}))
              :else (do (Thread/sleep interval-ms) (recur)))))))

(defn make-rag-store
  "Upload `files`, create a vector store `store-name` from them, and wait for ingestion.
  Returns the store id."
  [store-name files]
  (let [ids (mapv (comp :id upload-file) files)
        store (create-vector-store {:name store-name :file_ids ids})
        ready (await-vector-store (:id store))]
    (when (pos? (get-in ready [:file_counts :failed] 0))
      (throw (ex-info "Some files failed to ingest" {:store ready})))
    (:id store)))
