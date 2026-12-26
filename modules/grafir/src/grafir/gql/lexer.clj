(ns grafir.gql.lexer
  "GraphQL September 2026 lexical scanner with 1-based line/column tracking
   and pre-plan DoS limits (max document bytes and max token count)."
  (:require
    [clojure.string :as str])
  (:import
    (java.nio.charset
      StandardCharsets)))


(set! *warn-on-reflection* true)


(def default-opts
  "Default lexer DoS limit options."
  {:max-doc-bytes 65536
   :max-tokens 10000})


(defn- syntax-error
  [message line column]
  (ex-info message
           {:grafir/error-kind :syntax
            :locations [{:line line :column column}]}))


(defn- limit-error
  [message limit-kind limit actual line column]
  (ex-info message
           {:grafir/error-kind :limit
            :grafir/limit-kind limit-kind
            :limit limit
            :actual actual
            :locations [{:line line :column column}]}))


(defn- name-start?
  [^long code]
  (or (= code (int \_))
      (and (>= code (int \A)) (<= code (int \Z)))
      (and (>= code (int \a)) (<= code (int \z)))))


(defn- name-continue?
  [^long code]
  (or (name-start? code)
      (and (>= code (int \0)) (<= code (int \9)))))


(defn- digit?
  [^long code]
  (and (>= code (int \0)) (<= code (int \9))))


(defn- hex-digit-value
  [^long code]
  (cond
    (and (>= code (int \0)) (<= code (int \9))) (- code (int \0))
    (and (>= code (int \A)) (<= code (int \F))) (+ 10 (- code (int \A)))
    (and (>= code (int \a)) (<= code (int \f))) (+ 10 (- code (int \a)))
    :else -1))


(defn- blank-line?
  [^String s]
  (let [n (.length s)]
    (loop [i 0]
      (if (< i n)
        (let [c (.charAt s i)]
          (if (or (= c \space) (= c \tab))
            (recur (unchecked-inc i))
            false))
        true))))


(defn- leading-whitespace-count
  [^String s]
  (let [n (.length s)]
    (loop [i 0]
      (if (< i n)
        (let [c (.charAt s i)]
          (if (or (= c \space) (= c \tab))
            (recur (unchecked-inc i))
            i))
        i))))


(defn- split-block-lines
  [^String raw]
  (let [n (.length raw)]
    (loop [i 0
           start 0
           lines (transient [])]
      (if (< i n)
        (let [c (.charAt raw i)]
          (cond
            (= c \return)
            (let [next-i (if (and (< (unchecked-inc i) n)
                                  (= (.charAt raw (unchecked-inc i)) \newline))
                           (+ i 2)
                           (unchecked-inc i))]
              (recur next-i next-i (conj! lines (.substring raw start i))))

            (= c \newline)
            (recur (unchecked-inc i) (unchecked-inc i) (conj! lines (.substring raw start i)))

            :else
            (recur (unchecked-inc i) start lines)))
        (persistent! (conj! lines (.substring raw start n)))))))


(defn strip-block-string
  "Applies the GraphQL BlockStringValue(rawValue) indentation stripping algorithm."
  [^String raw]
  (let [lines (split-block-lines raw)
        line-count (count lines)
        common-indent (loop [i 1
                             ci nil]
                        (if (< i line-count)
                          (let [^String line (nth lines i)
                                indent (leading-whitespace-count line)]
                            (if (and (< indent (.length line))
                                     (or (nil? ci) (< indent ^long ci)))
                              (recur (unchecked-inc i) indent)
                              (recur (unchecked-inc i) ci)))
                          ci))
        dedented (if (and common-indent (pos? ^long common-indent))
                   (let [ci (long common-indent)]
                     (into [(nth lines 0)]
                           (map (fn [^String line]
                                  (if (> (.length line) ci)
                                    (.substring line ci)
                                    "")))
                           (subvec lines 1)))
                   lines)
        start-idx (loop [i 0]
                    (if (and (< i (count dedented))
                             (blank-line? (nth dedented i)))
                      (recur (unchecked-inc i))
                      i))
        end-idx (loop [i (dec (count dedented))]
                  (if (and (>= i start-idx)
                           (blank-line? (nth dedented i)))
                    (recur (unchecked-dec i))
                    (unchecked-inc i)))]
    (if (>= start-idx end-idx)
      ""
      (str/join "\n" (subvec dedented start-idx end-idx)))))


(defn- read-fixed-hex4
  [^String src pos n line col]
  (let [pos (long pos)
        n (long n)]
    (if (> (+ pos 4) n)
      (throw (syntax-error "Invalid Unicode escape sequence: expected 4 hex digits" line col))
      (let [d0 (hex-digit-value (int (.charAt src pos)))
            d1 (hex-digit-value (int (.charAt src (+ pos 1))))
            d2 (hex-digit-value (int (.charAt src (+ pos 2))))
            d3 (hex-digit-value (int (.charAt src (+ pos 3))))]
        (if (or (neg? d0) (neg? d1) (neg? d2) (neg? d3))
          (throw (syntax-error "Invalid Unicode escape sequence: expected 4 hex digits" line col))
          (+ (bit-shift-left d0 12)
             (bit-shift-left d1 8)
             (bit-shift-left d2 4)
             d3))))))


(defn- read-braced-unicode
  [^String src pos n line col]
  ;; pos points right after "\u{"
  (let [n (long n)]
    (loop [i (long pos)
           cp 0
           digits 0]
      (if (>= i n)
        (throw (syntax-error "Unterminated Unicode escape sequence" line col))
        (let [c (.charAt src i)]
          (if (= c \})
            (cond
              (zero? digits)
              (throw (syntax-error "Empty Unicode escape sequence" line col))

              (or (> cp 0x10FFFF)
                  (and (>= cp 0xD800) (<= cp 0xDFFF)))
              (throw (syntax-error (str "Invalid Unicode scalar value: " (format "U+%X" cp)) line col))

              :else
              [cp (unchecked-inc i) (+ digits 1)])
            (let [d (hex-digit-value (int c))]
              (if (neg? d)
                (throw (syntax-error (str "Invalid hex digit in Unicode escape: " c) line col))
                (let [next-cp (+ (bit-shift-left cp 4) d)]
                  (if (> next-cp 0x10FFFF)
                    (throw (syntax-error "Unicode escape value out of range" line col))
                    (recur (unchecked-inc i) next-cp (unchecked-inc digits))))))))))))


(defn- scan-block-string
  [^String src start-pos n start-line start-col]
  ;; start-pos points at the first quote of """
  (let [sb (StringBuilder.)
        start-pos (long start-pos)
        n (long n)]
    (loop [pos (+ start-pos 3)
           line start-line
           col (+ start-col 3)]
      (if (>= pos n)
        (throw (syntax-error "Unterminated block string" start-line start-col))
        (let [c (.charAt src pos)]
          (cond
            ;; Escaped triple quote \"""
            (and (= c \\)
                 (<= (+ pos 4) n)
                 (= (.charAt src (+ pos 1)) \")
                 (= (.charAt src (+ pos 2)) \")
                 (= (.charAt src (+ pos 3)) \"))
            (do
              (.append sb "\"\"\"")
              (recur (+ pos 4) line (+ col 4)))

            ;; Closing triple quote """
            (and (= c \")
                 (<= (+ pos 3) n)
                 (= (.charAt src (+ pos 1)) \")
                 (= (.charAt src (+ pos 2)) \"))
            [{:kind :string
              :value (strip-block-string (.toString sb))
              :block? true
              :loc {:line start-line :column start-col}}
             (+ pos 3)
             line
             (+ col 3)]

            (= c \return)
            (if (and (< (unchecked-inc pos) n)
                     (= (.charAt src (unchecked-inc pos)) \newline))
              (do
                (.append sb "\n")
                (recur (+ pos 2) (unchecked-inc line) 1))
              (do
                (.append sb "\n")
                (recur (unchecked-inc pos) (unchecked-inc line) 1)))

            (= c \newline)
            (do
              (.append sb \newline)
              (recur (unchecked-inc pos) (unchecked-inc line) 1))

            (and (< (int c) 0x0020) (not= c \tab))
            (throw (syntax-error (str "Invalid character in block string: " (format "U+%04X" (int c)))
                                 line col))

            :else
            (do
              (.append sb c)
              (recur (unchecked-inc pos) line (unchecked-inc col)))))))))


(defn- scan-string
  [^String src start-pos n start-line start-col]
  (let [start-pos (long start-pos)
        n (long n)]
    (if (and (<= (+ start-pos 3) n)
             (= (.charAt src (+ start-pos 1)) \")
             (= (.charAt src (+ start-pos 2)) \"))
      (scan-block-string src start-pos n start-line start-col)
      (let [sb (StringBuilder.)]
        (loop [pos (unchecked-inc start-pos)
               col (unchecked-inc start-col)]
          (if (>= pos n)
            (throw (syntax-error "Unterminated string" start-line start-col))
            (let [c (.charAt src pos)
                  code (int c)]
              (cond
                (= c \")
                [{:kind :string
                  :value (.toString sb)
                  :block? false
                  :loc {:line start-line :column start-col}}
                 (unchecked-inc pos)
                 start-line
                 (unchecked-inc col)]

                (or (= c \newline) (= c \return))
                (throw (syntax-error "Unterminated string" start-line start-col))

                (= c \\)
                (if (>= (unchecked-inc pos) n)
                  (throw (syntax-error "Unterminated escape sequence in string" start-line col))
                  (let [esc (.charAt src (unchecked-inc pos))]
                    (case esc
                      \" (do (.append sb \") (recur (+ pos 2) (+ col 2)))
                      \\ (do (.append sb \\) (recur (+ pos 2) (+ col 2)))
                      \/ (do (.append sb \/) (recur (+ pos 2) (+ col 2)))
                      \b (do (.append sb \backspace) (recur (+ pos 2) (+ col 2)))
                      \f (do (.append sb \formfeed) (recur (+ pos 2) (+ col 2)))
                      \n (do (.append sb \newline) (recur (+ pos 2) (+ col 2)))
                      \r (do (.append sb \return) (recur (+ pos 2) (+ col 2)))
                      \t (do (.append sb \tab) (recur (+ pos 2) (+ col 2)))
                      \u
                      (if (and (< (+ pos 2) n) (= (.charAt src (+ pos 2)) \{))
                        (let [[cp next-pos consumed] (read-braced-unicode src (+ pos 3) n start-line col)]
                          (.appendCodePoint sb (int cp))
                          (recur next-pos (+ col 3 consumed)))
                        (let [u1 (read-fixed-hex4 src (+ pos 2) n start-line col)]
                          (cond
                            ;; High surrogate must be paired with low surrogate \uXXXX
                            (and (>= u1 0xD800) (<= u1 0xDBFF))
                            (if (and (<= (+ pos 12) n)
                                     (= (.charAt src (+ pos 6)) \\)
                                     (= (.charAt src (+ pos 7)) \u))
                              (let [u2 (read-fixed-hex4 src (+ pos 8) n start-line (+ col 6))]
                                (if (and (>= u2 0xDC00) (<= u2 0xDFFF))
                                  (do
                                    (.append sb (char u1))
                                    (.append sb (char u2))
                                    (recur (+ pos 12) (+ col 12)))
                                  (throw (syntax-error "Invalid surrogate pair in Unicode escape" start-line col))))
                              (throw (syntax-error "Lone high surrogate in Unicode escape" start-line col)))

                            ;; Lone low surrogate
                            (and (>= u1 0xDC00) (<= u1 0xDFFF))
                            (throw (syntax-error "Lone low surrogate in Unicode escape" start-line col))

                            :else
                            (do
                              (.append sb (char u1))
                              (recur (+ pos 6) (+ col 6))))))
                      (throw (syntax-error (str "Invalid escape sequence: \\" esc) start-line col)))))

                (Character/isSurrogate c)
                (if (and (< (inc pos) n) (Character/isSurrogatePair c (.charAt src (inc pos))))
                  (do
                    (.append sb c)
                    (.append sb (.charAt src (inc pos)))
                    (recur (+ pos 2) (+ col 2)))
                  (throw (syntax-error "Lone surrogate in string" start-line col)))

                (and (< code 0x0020) (not= c \tab))
                (throw (syntax-error (str "Invalid character in string: " (format "U+%04X" code))
                                     start-line col))

                :else
                (do
                  (.append sb c)
                  (recur (unchecked-inc pos) (unchecked-inc col)))))))))))


(defn- scan-digits
  [^String src ^long pos ^long n]
  (loop [i pos]
    (if (and (< i n) (digit? (int (.charAt src i))))
      (recur (unchecked-inc i))
      i)))


(defn- scan-number
  [^String src start-pos n start-line start-col]
  (let [start-pos (long start-pos)
        n (long n)
        pos (if (= (.charAt src start-pos) \-)
              (unchecked-inc start-pos)
              start-pos)]
    (when (or (>= pos n) (not (digit? (int (.charAt src pos)))))
      (throw (syntax-error "Invalid number: expected digit after '-'" start-line start-col)))
    (let [first-digit (.charAt src pos)
          after-int (if (= first-digit \0)
                      (let [next-pos (unchecked-inc pos)]
                        (when (and (< next-pos n) (digit? (int (.charAt src next-pos))))
                          (throw (syntax-error "Invalid number: unexpected leading zero"
                                               start-line (+ start-col (- next-pos start-pos)))))
                        next-pos)
                      (scan-digits src (unchecked-inc pos) n))
          [after-frac is-float?]
          (if (and (< after-int n) (= (.charAt src after-int) \.))
            (let [frac-start (unchecked-inc after-int)
                  frac-end (scan-digits src frac-start n)]
              (when (= frac-end frac-start)
                (throw (syntax-error "Invalid number: expected digit after '.'"
                                     start-line (+ start-col (- frac-start start-pos)))))
              [frac-end true])
            [after-int false])
          [end-pos is-float?]
          (if (and (< after-frac n)
                   (let [ec (.charAt src after-frac)]
                     (or (= ec \e) (= ec \E))))
            (let [exp-sign (unchecked-inc after-frac)
                  exp-start (if (and (< exp-sign n)
                                     (let [sc (.charAt src exp-sign)]
                                       (or (= sc \+) (= sc \-))))
                              (unchecked-inc exp-sign)
                              exp-sign)
                  exp-end (scan-digits src exp-start n)]
              (when (= exp-end exp-start)
                (throw (syntax-error "Invalid number: expected digit in exponent"
                                     start-line (+ start-col (- exp-start start-pos)))))
              [exp-end true])
            [after-frac is-float?])]
      ;; Lookahead restriction: number cannot be followed by NameStart or '.'
      (when (< end-pos n)
        (let [next-ch (.charAt src end-pos)
              next-code (int next-ch)]
          (when (or (name-start? next-code) (= next-ch \.))
            (throw (syntax-error (str "Invalid number: unexpected character '" next-ch "'")
                                 start-line (+ start-col (- end-pos start-pos)))))))
      [{:kind (if is-float? :float :int)
        :value (.substring src start-pos end-pos)
        :loc {:line start-line :column start-col}}
       end-pos
       start-line
       (+ start-col (- end-pos start-pos))])))


(defn- scan-name
  [^String src start-pos n start-line start-col]
  (let [start-pos (long start-pos)
        n (long n)
        end-pos (loop [i (unchecked-inc start-pos)]
                  (if (and (< i n) (name-continue? (int (.charAt src i))))
                    (recur (unchecked-inc i))
                    i))]
    [{:kind :name
      :value (.substring src start-pos end-pos)
      :loc {:line start-line :column start-col}}
     end-pos
     start-line
     (+ start-col (- end-pos start-pos))]))


(defn tokenize
  "Tokenizes a GraphQL September 2026 source string into a vector of token maps,
   ending with an :eof token.

   Options:
   - :max-doc-bytes (default 65536): maximum UTF-8 byte length of source
   - :max-tokens    (default 10000): maximum number of non-EOF tokens"
  ([source]
   (tokenize source nil))
  ([^String source opts]
   (when-not (string? source)
     (throw (syntax-error "GraphQL source must be a string" 1 1)))
   (let [{:keys [max-doc-bytes max-tokens]} (merge default-opts opts)
         byte-len (alength (.getBytes source StandardCharsets/UTF_8))]
     (when (and max-doc-bytes (> byte-len (long max-doc-bytes)))
       (throw (limit-error
                (str "Document size " byte-len " bytes exceeds limit of " max-doc-bytes " bytes")
                :max-doc-bytes max-doc-bytes byte-len 1 1)))
     (let [n (.length source)]
       (loop [pos 0
              line 1
              col 1
              tok-count 0
              tokens (transient [])]
         (if (>= pos n)
           (persistent! (conj! tokens {:kind :eof :value nil :loc {:line line :column col}}))
           (let [c (.charAt source pos)
                 code (int c)]
             (cond
               ;; Ignored whitespace, comma, BOM
               (or (= c \space) (= c \tab) (= c \,) (= code 0xFEFF))
               (recur (unchecked-inc pos) line (unchecked-inc col) tok-count tokens)

               ;; Line terminators
               (= c \return)
               (if (and (< (unchecked-inc pos) n)
                        (= (.charAt source (unchecked-inc pos)) \newline))
                 (recur (+ pos 2) (unchecked-inc line) 1 tok-count tokens)
                 (recur (unchecked-inc pos) (unchecked-inc line) 1 tok-count tokens))

               (= c \newline)
               (recur (unchecked-inc pos) (unchecked-inc line) 1 tok-count tokens)

               ;; Comment (# ... until line terminator or EOF)
               (= c \#)
               (let [end-pos (loop [i (unchecked-inc pos)]
                               (if (< i n)
                                 (let [cc (.charAt source i)]
                                   (if (or (= cc \newline) (= cc \return))
                                     i
                                     (recur (unchecked-inc i))))
                                 i))]
                 (recur end-pos line (+ col (- end-pos pos)) tok-count tokens))

               ;; Token count limit check before scanning next token
               (and max-tokens (>= tok-count (long max-tokens)))
               (throw (limit-error
                        (str "Token count exceeds limit of " max-tokens)
                        :max-tokens max-tokens (unchecked-inc tok-count) line col))

               ;; Single-char punctuators
               (or (= c \!) (= c \$) (= c \&) (= c \() (= c \))
                   (= c \:) (= c \=) (= c \@) (= c \[) (= c \])
                   (= c \{) (= c \|) (= c \}))
               (recur (unchecked-inc pos) line (unchecked-inc col) (unchecked-inc tok-count)
                      (conj! tokens {:kind :punctuator
                                     :value (str c)
                                     :loc {:line line :column col}}))

               ;; Spread punctuator ...
               (= c \.)
               (if (and (<= (+ pos 3) n)
                        (= (.charAt source (+ pos 1)) \.)
                        (= (.charAt source (+ pos 2)) \.))
                 (recur (+ pos 3) line (+ col 3) (unchecked-inc tok-count)
                        (conj! tokens {:kind :punctuator
                                       :value "..."
                                       :loc {:line line :column col}}))
                 (throw (syntax-error "Unexpected character '.'" line col)))

               ;; Name
               (name-start? code)
               (let [[tok next-pos next-line next-col] (scan-name source pos n line col)]
                 (recur next-pos next-line next-col (unchecked-inc tok-count) (conj! tokens tok)))

               ;; Number (IntValue or FloatValue)
               (or (= c \-) (digit? code))
               (let [[tok next-pos next-line next-col] (scan-number source pos n line col)]
                 (recur next-pos next-line next-col (unchecked-inc tok-count) (conj! tokens tok)))

               ;; String or BlockString
               (= c \")
               (let [[tok next-pos next-line next-col] (scan-string source pos n line col)]
                 (recur next-pos next-line next-col (unchecked-inc tok-count) (conj! tokens tok)))

               :else
               (throw (syntax-error (str "Unexpected character '" c "'") line col))))))))))
