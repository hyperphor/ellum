(ns hyperphor.ellum.util
  (:require [clojure.data.json :as json]
            [clojure.string :as str])
  (:import [java.io BufferedReader InputStreamReader InputStream]
           [java.net URI]))

(defn read-json-safe
  [s]
  (try
    (json/read-str s :key-fn keyword)
    (catch Throwable _
      s)))

;;; HTTP errors
;;;
;;; hato throws (ex-info "status: 401" response) on an error status. The provider's own
;;; explanation ("API key expired", "model not found", ...) sits unparsed in the response
;;; body, and the ex-data also holds the request, API key header included. `request`
;;; rethrows such errors with that explanation in the message and the request left out.

(defn- error-detail
  "Pull the provider's error type and message out of a parsed error body.
  Handles Anthropic {:error {:type :message}}, OpenAI {:error {:message :type :code}},
  and Gemini's [{:error {:message :status}}]."
  [body]
  (let [body (if (sequential? body) (first body) body)
        err (when (map? body) (:error body))]
    (cond
      (map? err) {:type (some-> (or (:type err) (:status err) (:code err)) str)
                  :message (:message err)}
      (string? err) {:message err}
      (and (map? body) (:message body)) {:message (:message body)}
      :else nil)))

(defn- host-of [url]
  (try (.getHost (URI. (str url))) (catch Exception _ (str url))))

(defn http-error
  "Turn hato's exception for an error status into one whose message says what went wrong."
  [e url]
  (let [{:keys [status body]} (ex-data e)
        raw (if (instance? InputStream body) (try (slurp body) (catch Exception _ nil)) body)
        parsed (if (string? raw) (read-json-safe raw) raw)
        {:keys [type message]} (error-detail parsed)
        text (or message
                 (when (and (string? raw) (not (str/blank? raw)))
                   (subs raw 0 (min 500 (count raw)))))]
    (ex-info (str "HTTP " status " from " (host-of url)
                  (when type (str " (" type ")"))
                  (when text (str ": " text)))
             {:type :http-error
              :status status
              :url (str url)
              :error-type type
              :error-message message
              :body parsed})))

(defn request
  "Call a hato request fn (client/get, client/post, ...) on url and opts, rethrowing
  an error status as `http-error`."
  [f url opts]
  (try
    (f url opts)
    (catch clojure.lang.ExceptionInfo e
      (let [d (ex-data e)]
        (if (and (:status d) (contains? d :request))
          (throw (http-error e url))
          (throw e))))))

(defn extract-code
  "Extract a fenced code block from markdown text.
  Returns [type code rest-of-text] or nil if no block found."
  [s]
  (let [[m? type code] (re-find #"```(.*)\n([\s\S]*?)```" s)]
    (when m?
      [(keyword type) code (str/replace s m? "")])))

(defn extract-json
  "Extract and parse JSON from an LLM markdown response.
  Returns [parsed-json rest-of-text] or nil."
  [s]
  (let [[type code text] (extract-code s)]
    (if (= type :json)
      [(read-json-safe code) text]
      (let [xtract (or (re-find #"JSON[\s\S]*?(\[[\s\S]*\])" s)
                       (re-find #"(?s)[\s\S]*?(\[\s*\{[\s\S]*\}\s*\])" s))]
        (when xtract
          [(read-json-safe (second xtract)) s])))))

(defn extract-clojure
  "Extract and read a Clojure/EDN code block from an LLM markdown response.
  Returns [data rest-of-text] or nil."
  [s]
  (try
    (let [[type code text] (extract-code s)]
      (when (#{:clojure :edn} type)
        [(read-string code) text]))
    (catch Exception _
      nil)))

(defn parse-sse-stream
  "Parse a Server-Sent Events input stream into a lazy seq of parsed data maps.
  Skips [DONE] markers and non-data lines."
  [stream]
  (let [reader (BufferedReader. (InputStreamReader. ^java.io.InputStream stream "UTF-8"))]
    (->> (line-seq reader)
         (filter #(str/starts-with? % "data: "))
         (map #(subs % 6))
         (remove #(= % "[DONE]"))
         (map read-json-safe))))

(defn extract-and-parse
  "Try to extract JSON from LLM text output and return the parsed value.
  Returns parsed map/vector, or the raw string if extraction fails."
  [text]
  (or (when-let [[parsed _] (extract-json text)]
        parsed)
      (read-json-safe text)
      text))

(defn stream->channel
  "Read SSE stream into a core.async channel. Closes channel when stream ends."
  [stream ch]
  (require '[clojure.core.async :as async])
  (future
    (try
      (doseq [event (parse-sse-stream stream)]
        ((resolve 'clojure.core.async/put!) ch event))
      (finally
        ((resolve 'clojure.core.async/close!) ch)))))
