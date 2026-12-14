(ns hyperphor.ellum.http-error-test
  (:require [clojure.test :refer [deftest is testing]]
            [hyperphor.ellum.util :as util]))

(defn- hato-throws
  "A stand-in for a hato request fn that fails the way hato does."
  [status body]
  (fn [_url _opts]
    (throw (ex-info (str "status: " status)
                    {:status status
                     :body body
                     :request {:headers {"x-api-key" "sk-secret"}}}))))

(defn- caught [f url]
  (try (util/request f url {}) nil
       (catch clojure.lang.ExceptionInfo e e)))

(deftest test-http-error-messages
  (testing "Anthropic error body"
    (let [e (caught (hato-throws 401 "{\"type\":\"error\",\"error\":{\"type\":\"authentication_error\",\"message\":\"invalid x-api-key\"}}")
                    "https://api.anthropic.com/v1/messages")]
      (is (= "HTTP 401 from api.anthropic.com (authentication_error): invalid x-api-key" (ex-message e)))
      (is (= 401 (:status (ex-data e))))
      (is (= "invalid x-api-key" (:error-message (ex-data e))))))
  (testing "Gemini's array-wrapped error body"
    (let [e (caught (hato-throws 400 "[{\"error\":{\"code\":400,\"message\":\"API key expired. Please renew the API key.\",\"status\":\"INVALID_ARGUMENT\"}}]")
                    "https://generativelanguage.googleapis.com/v1beta/openai/chat/completions")]
      (is (= "HTTP 400 from generativelanguage.googleapis.com (INVALID_ARGUMENT): API key expired. Please renew the API key."
             (ex-message e)))))
  (testing "streamed body, non-JSON"
    (let [e (caught (hato-throws 502 (java.io.ByteArrayInputStream. (.getBytes "Bad Gateway")))
                    "https://api.openai.com/v1/chat/completions")]
      (is (= "HTTP 502 from api.openai.com: Bad Gateway" (ex-message e)))))
  (testing "the request, and its API key, is left out of ex-data"
    (let [e (caught (hato-throws 401 "{}") "https://api.anthropic.com/v1/messages")]
      (is (not (contains? (ex-data e) :request)))
      (is (not (re-find #"sk-secret" (pr-str (ex-data e)))))))
  (testing "other exceptions pass through"
    (let [e (caught (fn [_ _] (throw (ex-info "boom" {:x 1}))) "https://x")]
      (is (= "boom" (ex-message e))))))
