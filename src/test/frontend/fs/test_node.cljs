(ns frontend.fs.test-node
  "Test implementation of fs protocol for node.js"
  (:require [frontend.fs.protocol :as protocol]
            [logseq.common.path :as path]
            ["fs/promises" :as fsp]
            [promesa.core :as p]))

;; Most protocol fns are not defined. Define them as needed for tests
(defrecord NodeTestfs
           []
  protocol/Fs
  (read-file [_this dir path _options]
    (p/let [content (fsp/readFile (path/path-join dir path))]
      (str content)))
  (write-file! [_this _repo dir path content _opts]
    (fsp/writeFile (path/path-join dir path) content))
  (stat [_this fpath]
    (fsp/stat fpath)))
