(ns com.fulcrologic.rad.statechart.session
  "Deterministic conversion from Fulcro idents to statechart session IDs.

   Statechart session IDs must satisfy `::sc/id` (keyword, UUID, number, or string).
   Fulcro idents are vectors like `[:account/id #uuid \"abc\"]`, which are NOT valid session IDs.
   This namespace provides a one-way mapping from idents to keywords. Characters that are not ASCII
   letters or digits are encoded in the value, so different values keep different session IDs. UUIDs and
   tempids only lose their punctuation, which is always in the same place.

   Routed components use `send-to-self!` and do not need these helpers.
   Embedded (non-routed) components use `ident->session-id` to derive a deterministic session ID."
  (:require
   [clojure.string :as str]
   [com.fulcrologic.fulcro.algorithms.tempid :as tempid]
   [com.fulcrologic.guardrails.core :refer [=> >defn]]))

(def ^{:doc "The namespace used for all ident-derived session ID keywords.
             NOTE: This is kept as 'com.fulcrologic.rad.sc' for backward compatibility
             with existing persisted session IDs — do NOT change this value."}
  session-ns "com.fulcrologic.rad.sc")

(defn- encode
  "Replaces each character that isn't an ASCII letter or digit with `_<char code>_`, so no two strings
   have the same encoding."
  [s]
  (str/replace s #"[^a-zA-Z0-9]"
    (fn [c] (str "_" #?(:clj (int (first c)) :cljs (.charCodeAt c 0)) "_"))))

(defn- encode-key
  "Encodes only `_`, which separates the namespace from the name in a session ID."
  [s]
  (str/replace (str s) "_" "_95_"))

(>defn ident->session-id
  "Converts a Fulcro ident to a valid statechart session ID keyword.
The ident `[:account/id #uuid \"abc\"]` becomes `:com.fulcrologic.rad.sc/account_id--abc`.

The result is a namespaced keyword that:
- Satisfies `::sc/id`
- Is deterministic (same ident always produces same session-id)
- Differs for different idents: strings, keywords and numbers are encoded without dropping anything, and
  strings (`S`) and keywords (`KW`) are marked so that `42` and `\"42\"` differ"
  [[k v]]
  [vector? => keyword?]
  (let [v-str (cond
                (keyword? v) (str "KW" (encode (subs (str v) 1)))
                (string? v) (str "S" (encode v))
                (or (uuid? v) (tempid/tempid? v)) (str/replace (str v) #"[^a-zA-Z0-9]" "")
                :else (encode (str v)))
        n     (str (encode-key (namespace k)) "_" (encode-key (name k)) "--" v-str)]
    (keyword session-ns n)))
