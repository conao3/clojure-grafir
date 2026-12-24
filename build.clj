(ns build
  (:require
    [clojure.edn :as edn]
    [clojure.string :as str]
    [clojure.tools.build.api :as b]
    [deps-deploy.deps-deploy :as dd])
  (:import
    (java.net
      URI)
    (java.net.http
      HttpClient
      HttpRequest
      HttpRequest$BodyPublishers
      HttpResponse$BodyHandlers)
    (java.time
      Duration)))


(set! *warn-on-reflection* true)


(def ^:private root-deps-file "deps.edn")


(defn- read-project
  []
  (get-in (edn/read-string (slurp root-deps-file)) [:aliases :build :build/project]))


(defn- artifact-paths
  [{:keys [lib dir]} version]
  (let [artifact-name (name lib)
        class-dir (str "target/" artifact-name "/classes")
        jar-file (format "target/%s-%s.jar" artifact-name version)]
    {:artifact-name artifact-name
     :dir dir
     :src-dirs [(str dir "/src")]
     :class-dir class-dir
     :jar-file jar-file}))


(defn- artifact-basis
  [{:keys [dir]} version]
  (let [basis (b/create-basis {:project "deps.edn"
                               :dir dir})
        rewrite (fn [m]
                  (if (contains? m 'io.github.conao3/grafir)
                    (assoc m 'io.github.conao3/grafir {:mvn/version version})
                    m))]
    (-> basis
        (update :libs rewrite)
        (update :deps rewrite))))


(defn clean
  [_]
  (b/delete {:path "target"}))


(defn- build-artifact-jar!
  [project artifact]
  (let [{:keys [version url license]} project
        {:keys [lib description]} artifact
        {:keys [src-dirs class-dir jar-file]} (artifact-paths artifact version)
        basis (artifact-basis artifact version)]
    (b/write-pom {:class-dir class-dir
                  :lib lib
                  :version version
                  :basis basis
                  :src-dirs src-dirs
                  :scm {:url url
                        :connection (str "scm:git:" url ".git")
                        :tag (str "v" version)}
                  :pom-data [[:description description]
                             [:url url]
                             [:licenses
                              [:license
                               [:name license]
                               [:url "https://www.apache.org/licenses/LICENSE-2.0"]]]]})
    (b/copy-dir {:src-dirs src-dirs
                 :target-dir class-dir})
    (b/copy-file {:src "LICENSE"
                  :target (str class-dir "/META-INF/LICENSE")})
    (b/jar {:class-dir class-dir
            :jar-file jar-file})
    {:lib lib
     :jar-file jar-file
     :pom-file (b/pom-path {:lib lib :class-dir class-dir})}))


(defn jar
  "Build Clojars JAR and POM artifacts for both io.github.conao3/grafir and io.github.conao3/grafir-pg."
  [_]
  (clean nil)
  (let [project (read-project)]
    (mapv #(build-artifact-jar! project %) (:artifacts project))))


(defn- published?
  "Whether Clojars already serves version of lib. Any answer other than found or
   not found throws, so an outage never counts as unpublished."
  [lib version]
  (let [url (format "https://repo.clojars.org/%s/%s/%s/%s-%s.pom"
                    (str/replace (namespace lib) "." "/") (name lib) version (name lib) version)
        request (-> (HttpRequest/newBuilder (URI/create url))
                    (.timeout (Duration/ofSeconds 30))
                    (.method "HEAD" (HttpRequest$BodyPublishers/noBody))
                    (.build))
        response (.send (HttpClient/newHttpClient) request (HttpResponse$BodyHandlers/discarding))
        status (.statusCode response)]
    (case status
      200 true
      404 false
      (throw (ex-info (str "Unexpected Clojars status " status " for " url)
                      {:url url :status status})))))


(defn unpublished
  "Print and return the libs whose current version is not on Clojars."
  [_]
  (let [{:keys [version artifacts]} (read-project)
        libs (into [] (comp (map :lib) (remove #(published? % version))) artifacts)]
    (println (str version ":") (if (seq libs) (str/join " " libs) "all published"))
    libs))


(defn deploy
  "Build both artifacts and deploy to Clojars (grafir first, then grafir-pg)
   those whose version is not published yet, so a failed release can run again."
  [_]
  (let [version (:version (read-project))]
    (doseq [{:keys [lib jar-file pom-file]} (jar nil)]
      (if (published? lib version)
        (println "Already published:" (str lib) version)
        (dd/deploy {:installer :remote
                    :artifact jar-file
                    :pom-file pom-file})))))


(def ^:private version-sites
  [[root-deps-file #"(:version \")([0-9]+\.[0-9]+\.[0-9]+)(\")"]
   ["README.md" #"(io\.github\.conao3/grafir(?:-pg)?\s+\{:mvn/version \")([0-9]+\.[0-9]+\.[0-9]+)(\"\})"]])


(defn- next-version
  [current part]
  (let [[major minor patch] (mapv parse-long (str/split current #"\."))]
    (case (keyword part)
      :major (format "%d.0.0" (inc major))
      :minor (format "%d.%d.0" major (inc minor))
      :patch (format "%d.%d.%d" major minor (inc patch))
      (throw (ex-info (str "Unsupported bump part: " part) {:part part})))))


(defn bump
  "Bump the release version (:part :patch | :minor | :major) across version-sites and print the new version."
  [{:keys [part]}]
  (let [current (:version (read-project))
        updated (next-version current part)]
    (doseq [[f re] version-sites]
      (let [s (slurp f)]
        (when-not (re-find re s)
          (throw (ex-info (str "build: no version found in " f) {:file f})))
        (spit f (str/replace s re (fn [[_ pre _ post]] (str pre updated post))))))
    (println updated)))
