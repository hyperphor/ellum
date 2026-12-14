(ns hyperphor.ellum.endpoint-test
  "Pointing the :openai provider at other OpenAI-compatible services (Gemini and the like).
  HTTP is replaced at hato.client, so the real URL, header and body code runs; nothing leaves the machine."
  (:require [clojure.test :refer [deftest is testing]]
            [clojure.data.json :as json]
            [environ.core :as env]
            [hato.client :as client]
            [hyperphor.ellum.core :as llm]
            [hyperphor.ellum.providers.openai :as openai]))

(def ^:private chat-ok
  {:body {:choices [{:message {:role "assistant" :content "hi"} :finish_reason "stop"}]
          :usage {:prompt_tokens 1 :completion_tokens 1}}})

(defmacro ^:private capturing
  "Run body with hato's post/get replaced by stubs that record [method url opts] into `calls`
  (an atom the caller names) and answer a chat-completions success; `env-map` stands in for the environment."
  [calls env-map & body]
  `(with-redefs [env/env ~env-map
                 client/post (fn [url# opts#] (swap! ~calls conj [:post url# opts#]) chat-ok)
                 client/get (fn [url# opts#] (swap! ~calls conj [:get url# opts#]) {:body {:data [{:id "m1" :created 1}]}})]
     ~@body))

(defn- ask [provider & {:as more}]
  (llm/complete (merge {:provider provider :messages [{:role "user" :content "hello"}]} more)))

(deftest openai-itself-is-unchanged
  (let [calls (atom [])]
    (capturing calls {:openai-api-key "sk-openai"}
      (is (= "hi" (:content (ask :openai :model "gpt-4.1"))))
      (let [[method url opts] (first @calls)]
        (is (= :post method))
        (is (= "https://api.openai.com/v1/chat/completions" url))
        (is (= "Bearer sk-openai" (get-in opts [:headers "Authorization"])))
        (is (= "assistants=v2" (get-in opts [:headers "OpenAI-Beta"])))))))

(deftest openai-without-a-key-says-so
  (let [calls (atom [])]
    (capturing calls {}
      (is (thrown-with-msg? clojure.lang.ExceptionInfo #"OPENAI_API_KEY not set" (ask :openai :model "gpt-4.1")))
      (is (empty? @calls)))))

(deftest gemini-is-a-built-in-source
  (let [calls (atom [])]
    (capturing calls {:gemini-api-key "g-key"}
      (is (= "hi" (:content (ask :gemini :model "gemini-test"))))
      (let [[_ url opts] (first @calls)
            body (json/read-str (:body opts) :key-fn keyword)]
        (is (= "https://generativelanguage.googleapis.com/v1beta/openai/chat/completions" url))
        (is (= "Bearer g-key" (get-in opts [:headers "Authorization"])))
        (testing "OpenAI's beta header is not sent to another service"
          (is (not (contains? (:headers opts) "OpenAI-Beta"))))
        (is (= "gemini-test" (:model body)))
        (testing "plain max_tokens, which is what a compatible endpoint takes for a non-OpenAI model name"
          (is (contains? body :max_tokens)))
        (testing "the endpoint settings are not part of the request body"
          (is (not-any? #(re-find % (:body opts)) [#"endpoint" #"base-url" #"g-key" #"generativelanguage"])))))))

(deftest the-readme-example-works
  (let [calls (atom [])]
    (capturing calls {:gemini-api-key "g-key"}
      (is (= "hi" (llm/query :gemini "hello" :model "gemini-test")))
      (is (= "https://generativelanguage.googleapis.com/v1beta/openai/chat/completions" (second (first @calls)))))))

(deftest gemini-key-falls-back-to-google-api-key
  (let [calls (atom [])]
    (capturing calls {:google-api-key "from-google"}
      (ask :gemini :model "gemini-test")
      (is (= "Bearer from-google" (get-in (nth (first @calls) 2) [:headers "Authorization"]))))))

(deftest gemini-without-a-key-names-the-variables
  (let [calls (atom [])]
    (capturing calls {:openai-api-key "sk-openai"}      ; an OpenAI key must not be sent to Google
      (is (thrown-with-msg? clojure.lang.ExceptionInfo #"GEMINI_API_KEY or GOOGLE_API_KEY not set"
                            (ask :gemini :model "gemini-test")))
      (is (empty? @calls)))))

(deftest another-service-needs-a-model
  (let [calls (atom [])]
    (capturing calls {:gemini-api-key "g-key"}
      (let [e (try (ask :gemini) (catch clojure.lang.ExceptionInfo e e))]
        (is (instance? clojure.lang.ExceptionInfo e))
        (is (re-find #"No :model for provider :gemini" (ex-message e)))
        (is (empty? @calls) "nothing was sent")))))

(deftest a-source-with-a-default-model-needs-none-per-call
  (let [calls (atom [])
        src (llm/make-source {:base-provider :openai
                              :base-url "http://localhost:11434/v1/"   ; trailing slash, as people write it
                              :api-key-env :ollama-key
                              :headers {"X-Team" "dk"}
                              :default-model "llama-test"})]
    (capturing calls {:ollama-key "o-key"}
      (ask src)
      (let [[_ url opts] (first @calls)]
        (is (= "http://localhost:11434/v1/chat/completions" url) "no doubled slash")
        (is (= "Bearer o-key" (get-in opts [:headers "Authorization"])))
        (is (= "dk" (get-in opts [:headers "X-Team"])))
        (is (= "llama-test" (:model (json/read-str (:body opts) :key-fn keyword))))))))

(deftest an-endpoint-can-be-passed-on-the-request
  (let [calls (atom [])]
    (capturing calls {}
      (ask :openai :model "m" :endpoint {:base-url "http://x.test/v1" :api-key "literal-key"})
      (let [[_ url opts] (first @calls)]
        (is (= "http://x.test/v1/chat/completions" url))
        (is (= "Bearer literal-key" (get-in opts [:headers "Authorization"])))))))

(deftest streaming-uses-the-endpoint-too
  (let [calls (atom [])]
    (with-redefs [env/env {:gemini-api-key "g-key"}
                  client/post (fn [url opts]
                                (swap! calls conj [:post url opts])
                                {:body (java.io.ByteArrayInputStream. (.getBytes "data: [DONE]\n\n" "UTF-8"))})]
      (doall (llm/complete-stream {:provider :gemini :model "gemini-test"
                                   :messages [{:role "user" :content "hello"}]}))
      (let [[_ url opts] (first @calls)]
        (is (= "https://generativelanguage.googleapis.com/v1beta/openai/chat/completions" url))
        (is (= :stream (:as opts)))
        (is (= "Bearer g-key" (get-in opts [:headers "Authorization"])))))))

(deftest list-models-uses-the-endpoint
  (let [calls (atom [])]
    (capturing calls {:gemini-api-key "g-key"}
      (is (= ["m1"] (mapv :id (llm/list-models :gemini))))
      (let [[method url opts] (first @calls)]
        (is (= :get method))
        (is (= "https://generativelanguage.googleapis.com/v1beta/openai/models" url))
        (is (= "Bearer g-key" (get-in opts [:headers "Authorization"]))))
      (testing "and plain :openai still lists OpenAI's"
        (reset! calls [])
        (with-redefs [env/env {:openai-api-key "sk"}]
          (llm/list-models :openai))
        (is (= "https://api.openai.com/v1/models" (second (first @calls))))))))

(deftest the-endpoint-does-not-leak-between-calls
  (let [calls (atom [])]
    (capturing calls {:gemini-api-key "g-key" :openai-api-key "sk-openai"}
      (ask :gemini :model "gemini-test")
      (ask :openai :model "gpt-4.1")
      (is (= ["https://generativelanguage.googleapis.com/v1beta/openai/chat/completions"
              "https://api.openai.com/v1/chat/completions"]
             (mapv second @calls)))
      (is (nil? openai/*endpoint*)))))

(deftest endpoint-options-need-an-openai-base
  (is (thrown-with-msg? clojure.lang.ExceptionInfo #"only supported with :base-provider :openai"
                        (llm/make-source {:base-provider :anthropic :base-url "http://x.test"})))
  (testing "and an exception from make-source does not carry the key"
    (let [e (try (llm/make-source {:base-provider :anthropic :api-key "secret-key"})
                 (catch clojure.lang.ExceptionInfo e e))]
      (is (not (re-find #"secret-key" (pr-str (ex-data e))))))))

(deftest which-token-limit-is-sent
  (let [calls (atom [])
        sent-key (fn [provider model]
                   (reset! calls [])
                   (ask provider :model model :max-tokens 100)
                   (let [body (json/read-str (:body (nth (first @calls) 2)) :key-fn keyword)]
                     (first (filter #{:max_tokens :max_completion_tokens} (keys body)))))]
    (capturing calls {:openai-api-key "sk" :gemini-api-key "g"}
      (testing "OpenAI itself always gets max_completion_tokens, whatever the model's name"
        (doseq [m ["gpt-4o" "gpt-4.1" "chat-latest" "gpt-6.1-terra" "o3" "some-new-name"]]
          (is (= :max_completion_tokens (sent-key :openai m)) m)))
      (testing "another service gets max_tokens, unless it's proxying an OpenAI reasoning model"
        (is (= :max_tokens (sent-key :gemini "gemini-2.5-pro")))
        (is (= :max_completion_tokens (sent-key :gemini "gpt-6.1-terra")))))))
