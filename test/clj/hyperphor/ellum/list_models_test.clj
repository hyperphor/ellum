(ns hyperphor.ellum.list-models-test
  "list-models, its chat filter, and finding a provider's key. HTTP is stubbed at hato.client."
  (:require [clojure.test :refer [deftest is testing]]
            [environ.core :as env]
            [hato.client :as client]
            [hyperphor.ellum.core :as llm]))

(defn- ids [models] (mapv :id models))

(deftest chat-model-filter
  (doseq [id ["gpt-4.1" "gpt-5" "o3-mini" "chatgpt-4o-latest" "gpt-4o-search-preview" "codex-mini-latest"
              "claude-opus-5-5" "gemini-2.5-pro" "gemini-2.5-flash" "gemma-3-27b-it" "chat-latest"
              "gpt-6.1-sol-healthcare" "gemini-omni-1.2-flash" "olive-1"]]
    (is (llm/chat-model? id) id))
  (doseq [id ["text-embedding-3-large" "gemini-embedding-001" "whisper-1" "tts-1-hd" "gpt-4o-mini-tts"
              "gpt-4o-transcribe" "gpt-4o-audio-preview" "gpt-realtime" "dall-e-3" "gpt-image-1"
              "imagen-4.0-generate-001" "veo-3.0-generate-001" "sora-2" "omni-moderation-latest"
              "computer-use-preview" "davinci-002" "babbage-002" "aqa"
              "gpt-live-1" "gemini-3.8-live" "gemini-4-live-translate" "lyria-3.5" "nano-banana-pro-preview"
              "gemini-nano-banana-3" "genie-4" "gemini-robotics-er-2-preview" "deep-research-preview-04-2026"
              "antigravity-preview-latest"]]
    (is (not (llm/chat-model? id)) id)))

(deftest openai-list-is-sorted-and-filterable
  (with-redefs [env/env {:openai-api-key "sk"}
                client/get (fn [_ _] {:body {:data [{:id "whisper-1"} {:id "gpt-5"} {:id "gpt-4.1"} {:id "dall-e-3"}]}})]
    (is (= ["dall-e-3" "gpt-4.1" "gpt-5" "whisper-1"] (ids (llm/list-models :openai))))
    (is (= ["gpt-4.1" "gpt-5"] (ids (llm/list-models :openai {:chat-only? true}))))))

(deftest gemini-ids-lose-their-models-prefix
  (with-redefs [env/env {:gemini-api-key "g"}
                client/get (fn [_ _] {:body {:data [{:id "models/gemini-2.5-pro"} {:id "models/gemini-embedding-001"}]}})]
    (is (= ["gemini-2.5-pro"] (ids (llm/list-models :gemini {:chat-only? true}))))))

(deftest anthropic-lists-every-page
  (let [calls (atom [])]
    (with-redefs [env/env {:anthropic-api-key "a"}
                  client/get (fn [_ {:keys [query-params]}]
                               (swap! calls conj query-params)
                               {:body (if (:after_id query-params)
                                        {:data [{:id "claude-b"}] :has_more false :last_id "claude-b"}
                                        {:data [{:id "claude-a"}] :has_more true :last_id "claude-a"})})]
      (is (= ["claude-a" "claude-b"] (ids (llm/list-models :anthropic))))
      (is (= [{:limit 1000} {:limit 1000 :after_id "claude-a"}] @calls)))))

(deftest finding-keys
  (is (= ["ANTHROPIC_API_KEY"] (llm/key-env-vars :anthropic)))
  (is (= ["OPENAI_API_KEY"] (llm/key-env-vars :openai)))
  (is (= ["GEMINI_API_KEY" "GOOGLE_API_KEY"] (llm/key-env-vars :gemini)))
  (with-redefs [env/env {:google-api-key "g"}]
    (is (llm/has-key? :gemini))
    (is (not (llm/has-key? :openai))))
  (testing "a missing key is named when listing"
    (with-redefs [env/env {}]
      (is (thrown-with-msg? clojure.lang.ExceptionInfo #"GEMINI_API_KEY or GOOGLE_API_KEY not set"
                            (llm/list-models :gemini))))))
