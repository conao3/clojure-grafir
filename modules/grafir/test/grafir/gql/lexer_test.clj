(ns grafir.gql.lexer-test
  (:require
    [clojure.test :refer [deftest is testing]]
    [grafir.gql.lexer :as lexer]))


(set! *warn-on-reflection* true)


(defn- syntax-error-loc
  [source]
  (try
    (lexer/tokenize source)
    nil
    (catch clojure.lang.ExceptionInfo e
      (when (= :syntax (:grafir/error-kind (ex-data e)))
        {:message (ex-message e)
         :loc (first (:locations (ex-data e)))}))))


(deftest unicode-surrogates-and-braced-escapes-test
  (testing "multibyte UTF-8 literals, fixed-width surrogate pairs, and variable-width \\u{...} escapes"
    (let [tokens (lexer/tokenize "\"こんにちは\" \"\\u3042\" \"\\uD83D\\uDE00\" \"\\u{41}\\u{3042}\\u{1F600}\\u{10FFFF}\"")]
      (is (= ["こんにちは" "あ" "😀" (str "Aあ😀" (String. (Character/toChars 0x10FFFF)))]
             (mapv :value (butlast tokens))))))

  (testing "UTF-8 byte length limit counts multibyte bytes rather than UTF-16 code units"
    ;; "あ" is 3 UTF-8 bytes, plus 2 quotes = 5 bytes total
    (is (= 2 (count (lexer/tokenize "\"あ\"" {:max-doc-bytes 5}))))
    (try
      (lexer/tokenize "\"あ\"" {:max-doc-bytes 4})
      (is false "Expected :max-doc-bytes limit error")
      (catch clojure.lang.ExceptionInfo e
        (is (= :limit (:grafir/error-kind (ex-data e))))
        (is (= :max-doc-bytes (:grafir/limit-kind (ex-data e)))))))

  (testing "rejects lone surrogates and malformed braced unicode escapes"
    (doseq [bad ["\"\\uD83D\""
                 "\"\\uDC00\""
                 "\"\\uD83D\\u0041\""
                 "\"\\u{}\""
                 "\"\\u{D800}\""
                 "\"\\u{DFFF}\""
                 "\"\\u{110000}\""
                 "\"\\u{12G}\""
                 "\"\\u{1234\""]]
      (is (some? (syntax-error-loc bad)) (str "Expected syntax error for " bad)))))


(deftest block-string-mixed-line-endings-and-locations-test
  (testing "mixed CRLF, CR, and LF inside block strings strip indentation and track line/column accurately"
    (let [src (str "\"\"\"\r\n"
                   "  こんにちは\r"
                   "    世界\n"
                   "  \\\"\"\"\r\n"
                   "\"\"\"  afterField")
          [bstr name-tok eof-tok] (lexer/tokenize src)]
      (is (= :string (:kind bstr)))
      (is (true? (:block? bstr)))
      (is (= "こんにちは\n  世界\n\"\"\"" (:value bstr)))
      (is (= {:line 1 :column 1} (:loc bstr)))
      (is (= {:kind :name :value "afterField" :loc {:line 5 :column 6}}
             name-tok))
      (is (= {:line 5 :column 16} (:loc eof-tok)))))

  (testing "comments and top-level CRLF / CR line terminators advance lines cleanly"
    (let [src "# マルチバイト comment\r\n{ a\rb\nc }"
          toks (butlast (lexer/tokenize src))]
      (is (= [{:line 2 :column 1}
              {:line 2 :column 3}
              {:line 3 :column 1}
              {:line 4 :column 1}
              {:line 4 :column 3}]
             (mapv :loc toks))))))


(deftest numeric-scanning-and-lookahead-test
  (testing "accepts valid integer and floating-point tokens"
    (let [toks (butlast (lexer/tokenize "0 -0 -42 3.14 1e10 2.5E-3 -0.5e+2"))]
      (is (= [[:int "0"]
              [:int "-0"]
              [:int "-42"]
              [:float "3.14"]
              [:float "1e10"]
              [:float "2.5E-3"]
              [:float "-0.5e+2"]]
             (mapv (juxt :kind :value) toks)))))

  (testing "rejects forbidden numeric lookaheads and malformed numbers with accurate locations"
    (is (= {:line 1 :column 2} (:loc (syntax-error-loc "1a"))))
    (is (= {:line 1 :column 2} (:loc (syntax-error-loc "0x1"))))
    (is (= {:line 1 :column 3} (:loc (syntax-error-loc "1."))))
    (is (= {:line 1 :column 2} (:loc (syntax-error-loc "01"))))
    (is (= {:line 1 :column 3} (:loc (syntax-error-loc "-01"))))
    (is (= {:line 1 :column 1} (:loc (syntax-error-loc "-"))))
    (is (= {:line 1 :column 3} (:loc (syntax-error-loc "1e"))))
    (is (= {:line 1 :column 4} (:loc (syntax-error-loc "1e+"))))
    (is (= {:line 1 :column 4} (:loc (syntax-error-loc "1.2.3"))))
    (is (= {:line 1 :column 2} (:loc (syntax-error-loc "1_0"))))))


(deftest raw-surrogate-test
  (doseq [unit [0xD800 0xDC00]]
    (is (= {:line 2 :column 3}
           (:loc (syntax-error-loc (str "\n\"a" (char unit) "\""))))))
  (is (= "😀" (:value (first (lexer/tokenize "\"😀\""))))))
