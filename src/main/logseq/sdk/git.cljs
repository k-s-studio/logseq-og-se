(ns logseq.sdk.git
  (:require [promesa.core :as p]
            [frontend.state :as state]
            [frontend.config :as config]
            [frontend.fs :as fs]))

(def unsupported-message
  "Running git commands from plugins is not supported in Logseq-OG-SE.")

(defn ^:export exec_command
  "Runs nothing. Kept so that plugins get a failed git result instead of a
  missing method."
  [_args]
  (p/resolved #js {:stdout "" :stderr unsupported-message :exitCode 128}))

(defn ^:export load_ignore_file
  []
  (when-let [repo (state/get-current-repo)]
    (p/let [file ".gitignore"
            dir (config/get-repo-dir repo)
            _ (fs/create-if-not-exists repo dir file)
            content (fs/read-file dir file)]
      content)))

(defn ^:export save_ignore_file
  [content]
  (when-let [repo (and (string? content) (state/get-current-repo))]
    (p/let [file ".gitignore"
            dir (config/get-repo-dir repo)
            _ (fs/write-plain-text-file! repo dir file content {:skip-compare? true})])))
