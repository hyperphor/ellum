(ns hyperphor.ellum.core-test
  (:require [clojure.test :refer [deftest is testing]]
            [hyperphor.ellum.core :as llm]
            [hyperphor.ellum.tools :as tools]
            [hyperphor.ellum.schema :as schema]
            [hyperphor.ellum.util :as util]
            [hyperphor.ellum.providers.openai :as openai]
            [hyperphor.ellum.providers.anthropic :as anthropic]))

;;; Unit tests — no API calls required

(deftest test-extract-code
  (testing "extracts json block"
    (let [md "Here is the data:\n```json\n{\"key\": \"value\"}\n```\nDone."
          [type code _] (util/extract-code md)]
      (is (= :json type))
      (is (= "{\"key\": \"value\"}" (.trim code)))))

  (testing "returns nil for no block"
    (is (nil? (util/extract-code "no code here")))))

(deftest test-read-json-safe
  (testing "parses valid JSON"
    (is (= {:a 1} (util/read-json-safe "{\"a\": 1}"))))
  (testing "returns input on invalid JSON"
    (is (= "not json" (util/read-json-safe "not json")))))

(deftest test-schema-coerce
  (testing "string passthrough"
    (is (= "hello" (schema/coerce {:type "string"} "hello"))))
  (testing "number coercion"
    (is (= 42.0 (schema/coerce {:type "number"} "42"))))
  (testing "boolean coercion"
    (is (= true (schema/coerce {:type "boolean"} "true"))))
  (testing "array coercion"
    (is (= ["a" "b"] (schema/coerce {:type "array" :items {:type "string"}} ["a" "b"])))))

(deftest test-object-schema
  (let [s (schema/object-schema {:name (schema/string-schema "person name")
                                 :age (schema/number-schema "person age")}
                                :required ["name"])]
    (is (= "object" (:type s)))
    (is (= ["name"] (:required s)))
    (is (contains? (:properties s) :name))))

(deftest test-make-tool
  (let [t (tools/make-tool "add"
                           "Add two numbers"
                           {:type "object"
                            :properties {:a {:type "number"} :b {:type "number"}}
                            :required ["a" "b"]}
                           (fn [{:keys [a b]}] (+ a b)))]
    (is (= "add" (:name t)))
    (is (fn? (:fn t)))))

(deftest test-tool-dispatch
  (let [add-tool (tools/make-tool "add" "Add" {} (fn [{:keys [a b]}] (+ a b)))
        tool-call {:id "call_1" :name "add" :arguments {:a 3 :b 4}}]
    (is (= {:id "call_1" :name "add" :result 7}
           (tools/dispatch [add-tool] tool-call)))))

(deftest test-tool-not-found
  (is (thrown? Exception (tools/dispatch [] {:id "x" :name "missing" :arguments {}}))))

(deftest test-openai-normalize-response
  (let [raw {:choices [{:message {:role "assistant"
                                  :content "Hello!"
                                  :tool_calls nil}
                        :finish_reason "stop"}]
             :usage {:prompt_tokens 10 :completion_tokens 5}}
        normalized (openai/normalize-response raw)]
    (is (= "Hello!" (:content normalized)))
    (is (= :stop (:stop-reason normalized)))
    (is (= 10 (get-in normalized [:usage :input-tokens])))
    (is (= 5 (get-in normalized [:usage :output-tokens])))))

(deftest test-openai-normalize-tool-call-response
  (let [raw {:choices [{:message {:role "assistant"
                                  :content nil
                                  :tool_calls [{:id "call_1"
                                               :type "function"
                                               :function {:name "get_weather"
                                                          :arguments "{\"location\":\"NYC\"}"}}]}
                        :finish_reason "tool_calls"}]
             :usage {:prompt_tokens 20 :completion_tokens 15}}
        normalized (openai/normalize-response raw)]
    (is (= :tool-calls (:stop-reason normalized)))
    (is (= [{:id "call_1" :name "get_weather" :arguments {:location "NYC"}}]
           (:tool-calls normalized)))))

(deftest test-anthropic-normalize-response
  (let [raw {:content [{:type "text" :text "Hello from Claude!"}]
             :stop_reason "end_turn"
             :usage {:input_tokens 8 :output_tokens 4}}
        normalized (anthropic/normalize-response raw)]
    (is (= "Hello from Claude!" (:content normalized)))
    (is (= :stop (:stop-reason normalized)))
    (is (= 8 (get-in normalized [:usage :input-tokens])))))

(deftest test-openai-normalize-refusal
  (let [raw {:choices [{:message {:role "assistant"
                                  :content nil
                                  :refusal "I can't help with that."}
                        :finish_reason "stop"}]
             :usage {:prompt_tokens 10 :completion_tokens 5}}
        normalized (openai/normalize-response raw)]
    (is (nil? (:content normalized)))
    (is (= "I can't help with that." (:refusal normalized)))
    (is (= :refusal (:stop-reason normalized)))))

(deftest test-anthropic-normalize-refusal-stop-reason
  (testing "no explanatory text available"
    (let [raw {:content []
               :stop_reason "refusal"
               :usage {:input_tokens 5 :output_tokens 0}}
          normalized (anthropic/normalize-response raw)]
      (is (= :refusal (:stop-reason normalized)))
      (is (= "No explanation given"
             (:refusal normalized)))))
  (testing "explanatory text present is surfaced as the refusal"
    (let [raw {:content [{:type "text" :text "I can't help with that request."}]
               :stop_reason "refusal"
               :usage {:input_tokens 5 :output_tokens 3}}
          normalized (anthropic/normalize-response raw)]
      (is (= :refusal (:stop-reason normalized)))
      (is (= "I can't help with that request." (:refusal normalized))))))

(deftest test-ensure-content
  (testing "returns content when present"
    (is (= "hi" (#'llm/ensure-content {:content "hi" :stop-reason :stop}))))
  (testing "throws an informative error on refusal"
    (let [e (try (#'llm/ensure-content {:content nil :stop-reason :refusal
                                        :refusal "I can't help with that."})
                 (catch Exception e e))]
      (is (some? e))
      (is (re-find #"refusal" (ex-message e)))
      (is (re-find #"I can't help with that\." (ex-message e)))))
  (testing "throws an informative error when content is otherwise missing"
    (let [e (try (#'llm/ensure-content {:content nil :stop-reason :length})
                 (catch Exception e e))]
      (is (some? e))
      (is (re-find #"length" (ex-message e))))))

(deftest test-anthropic-normalize-tool-call-response
  (let [raw {:content [{:type "tool_use"
                        :id "toolu_01"
                        :name "calculator"
                        :input {:expression "2+2"}}]
             :stop_reason "tool_use"
             :usage {:input_tokens 30 :output_tokens 20}}
        normalized (anthropic/normalize-response raw)]
    (is (= :tool-calls (:stop-reason normalized)))
    (is (= [{:id "toolu_01" :name "calculator" :arguments {:expression "2+2"}}]
           (:tool-calls normalized)))))

(deftest test-openai-normalize-models
  (let [raw {:data [{:id "gpt-4.1" :object "model" :created 1234 :owned_by "openai"}]}
        normalized (openai/normalize-models raw)]
    (is (= [{:id "gpt-4.1" :created 1234 :raw (first (:data raw))}]
           normalized))))

(deftest test-anthropic-normalize-models
  (let [raw {:data [{:type "model" :id "claude-opus-4-8"
                     :display_name "Claude Opus 4.8" :created_at "2026-01-01T00:00:00Z"}]}
        normalized (anthropic/normalize-models raw)]
    (is (= [{:id "claude-opus-4-8" :name "Claude Opus 4.8"
             :created "2026-01-01T00:00:00Z" :raw (first (:data raw))}]
           normalized))))

(deftest test-tool-result-messages
  (let [results [{:id "call_1" :name "add" :result 7}
                 {:id "call_2" :name "mul" :result 12}]]
    (testing "openai format"
      (let [msgs (mapv tools/result->openai-message results)]
        (is (= :tool (:role (first msgs))))
        (is (= "call_1" (:tool-call-id (first msgs))))))
    (testing "anthropic batched format"
      (let [msg (tools/results->anthropic-user-message results)]
        (is (= :user (:role msg)))
        (is (= 2 (count (:content msg))))
        (is (= "tool_result" (:type (first (:content msg)))))))))

(deftest test-chat-session
  (testing "chat state management"
    (let [session (llm/chat {:provider :openai})]
      (is (fn? (:send! session)))
      (is (fn? (:history session)))
      (is (fn? (:clear! session)))
      (is (= [] ((:history session)))))))

;;; OpenAI Responses API / vector-store RAG

(def ^:private raw-responses-response
  {:id "resp_1"
   :status "completed"
   :output [{:type "file_search_call" :id "fs_1" :status "completed"}
            {:type "message" :role "assistant"
             :content [{:type "output_text" :text "Melanoma "
                        :annotations [{:type "file_citation" :file_id "file-a" :filename "a.pdf" :index 3}]}
                       {:type "output_text" :text "is a cancer."
                        :annotations [{:type "file_citation" :file_id "file-a" :filename "a.pdf" :index 9}]}]}]
   :usage {:input_tokens 100 :output_tokens 7}})

(deftest test-openai-normalize-responses-response
  (let [n (openai/normalize-responses-response raw-responses-response)]
    (is (= "Melanoma is a cancer." (:content n)))
    (is (= [{:file-id "file-a" :filename "a.pdf"}] (:citations n)))
    (is (= "resp_1" (:response-id n)))
    (is (= :stop (:stop-reason n)))
    (is (= {:input-tokens 100 :output-tokens 7} (:usage n))))

  (testing "function calls use call_id as :id"
    (let [n (openai/normalize-responses-response
             {:status "completed"
              :output [{:type "function_call" :id "fc_1" :call_id "call_1"
                        :name "get_weather" :arguments "{\"location\":\"NYC\"}"}]})]
      (is (= :tool-calls (:stop-reason n)))
      (is (= [{:id "call_1" :name "get_weather" :arguments {:location "NYC"}}] (:tool-calls n)))))

  (testing "truncation"
    (is (= :length (:stop-reason (openai/normalize-responses-response
                                  {:status "incomplete"
                                   :incomplete_details {:reason "max_output_tokens"}
                                   :output []}))))))

(deftest test-openai-responses-request-body
  (let [body (openai/responses-request-body
              {:system "be brief"
               :vector-store-ids ["vs_1"]
               :max-num-results 5
               :response-format (schema/openai-json-schema-format "p" {:type "object"})
               :tools [{:name "f" :description "d" :parameters {:type "object"}}]
               :messages [{:role :user :content "hi"}
                          {:role :assistant :tool-calls [{:id "call_1" :name "f" :arguments {:x 1}}]}
                          {:role :tool :tool-call-id "call_1" :content "ok"}]})]
    (is (= "be brief" (:instructions body)))
    (is (= [{:type "file_search" :vector_store_ids ["vs_1"] :max_num_results 5}
            {:type "function" :name "f" :description "d" :parameters {:type "object"}}]
           (:tools body)))
    (is (= {:format {:type "json_schema" :name "p" :schema {:type "object"} :strict true}}
           (:text body)))
    (is (= [{:role "user" :content "hi"}
            {:type "function_call" :call_id "call_1" :name "f" :arguments "{\"x\":1}"}
            {:type "function_call_output" :call_id "call_1" :output "ok"}]
           (:input body)))))

(deftest test-openai-rag-source
  (let [posted (atom nil)
        src (llm/make-source {:base-provider :openai
                              :vector-store-ids ["vs_1"]
                              :max-num-results 3
                              :system-prompt "use the docs"})]
    (with-redefs [openai/api-post (fn [path body] (reset! posted [path body]) raw-responses-response)]
      (is (= "Melanoma is a cancer." (llm/query src "what is melanoma?")))
      (let [[path body] @posted]
        (is (= "/responses" path))
        (is (= "use the docs" (:instructions body)))
        (is (= [{:type "file_search" :vector_store_ids ["vs_1"] :max_num_results 3}]
               (:tools body)))))))

(comment
  ;;; Integration tests — require API keys TODO set this up

  (llm/query :openai "Say hello in one word")

  (llm/query :anthropic "Say hello in one word")

  (llm/list-models :openai)

  (llm/list-models :anthropic)

  (let [weather-tool (llm/make-tool
                      "get_weather"
                      "Get current weather for a location"
                      {:type "object"
                       :properties {:location {:type "string" :description "City name"}}
                       :required ["location"]}
                      (fn [{:keys [location]}]
                        (str "Sunny, 72°F in " location)))
        response (llm/run-agent
                  {:provider :openai
                   :messages [{:role :user :content "What's the weather in NYC and LA?"}]
                   :tools [weather-tool]})]
    (:content response))

  (let [s (llm/chat {:provider :anthropic :system "You are a helpful assistant"})]
    (println (:content ((:send! s) "What is 2+2?")))
    (println (:content ((:send! s) "Multiply that by 3")))
    ((:history s)))

  (llm/query-structured
   :openai
   "Extract: John Smith is 35 years old"
   "person"
   (llm/object-schema {:name (llm/string-schema "full name")
                        :age (llm/number-schema "age in years")}
                       :required ["name" "age"])))

(deftest test-anthropic-server-tools
  (testing "the answer is the text after the last server-tool block, citation splits joined"
    (let [raw {:content [{:type "text" :text "Let me search."}
                         {:type "server_tool_use" :id "s1" :name "web_search" :input {:query "q"}}
                         {:type "web_search_tool_result" :tool_use_id "s1" :content []}
                         {:type "text" :text "The answer is "}
                         {:type "text" :text "42" :citations [{:url "u"}]}
                         {:type "text" :text "."}]
               :stop_reason "end_turn"}]
      (is (= "The answer is 42." (:content (anthropic/normalize-response raw))))))
  (testing "a paused turn is resumed with its content; server tools and options reach the request"
    (let [paused [{:type "server_tool_use" :id "s1" :name "web_search" :input {:query "q"}}]
          sent   (atom [])
          rounds (atom [])]
      (with-redefs [anthropic/api-post (fn [_ body _]
                                         (swap! sent conj [body anthropic/*api-key* anthropic/*timeout*])
                                         (if (= 1 (count @sent))
                                           {:content paused :stop_reason "pause_turn"}
                                           {:content [{:type "text" :text "done"}] :stop_reason "end_turn"}))]
        (is (= "done" (llm/query :anthropic "hi" :server-tools [anthropic/web-search] :api-key "k"
                                 :timeout 1000 :on-round #(swap! rounds conj (:stop-reason %))))))
      (let [[[b1 k t] [b2]] @sent]
        (is (= ["k" 1000] [k t]))
        (is (= [anthropic/web-search] (:tools b1)))
        (is (= {:role "assistant" :content paused} (last (:messages b2)))))
      (is (= [:pause_turn :stop] @rounds)))))

(deftest resolve-model-test
  (is (= {:provider :anthropic :model "claude-haiku-5-5"} (llm/resolve-model :claude-haiku-5-5)))
  (is (= {:provider :openai :model "gpt-6.1-terra"} (llm/resolve-model "gpt-6.1-terra")))
  (is (= {:provider :openai :model "o4-mini"} (llm/resolve-model :o4-mini)))
  (is (= {:provider :gemini :model "gemini-3.5-flash-lite"} (llm/resolve-model :gemini-3.5-flash-lite)))
  (is (= {:provider :openai :model "my-model"} (llm/resolve-model {:provider "openai" :model :my-model})))
  (with-redefs [llm/has-key? (constantly false)]
    (is (thrown-with-msg? clojure.lang.ExceptionInfo #"Can't tell which provider" (llm/resolve-model :mystery)))))
