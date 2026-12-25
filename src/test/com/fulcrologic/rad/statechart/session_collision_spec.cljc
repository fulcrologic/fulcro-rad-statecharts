(ns com.fulcrologic.rad.statechart.session-collision-spec
  "RULE: two different records, or two different reports, never share a statechart session.

   When they share one, an action on the first is applied to the second: saving part 1-23 sends part 12-3.

   How to read the specs:

   * CONTROL - works with or without the bug, which shows that the test itself is sound.
   * PROVE - fails with the bug.
   * GUARD - works with the bug, and fails for a fix that only moves the problem to other ids.

   The charts, expressions and Fulcro state are real. Only the server is faked. Events go to the session id that the
   library recorded for the form, not to one computed here."
  (:require
   [com.fulcrologic.fulcro.algorithms.tx-processing :as txn]
   [com.fulcrologic.fulcro.algorithms.tx-processing.synchronous-tx-processing :as stx]
   [com.fulcrologic.fulcro.application :as app]
   [com.fulcrologic.fulcro.components :as comp :refer [defsc]]
   [com.fulcrologic.rad.attributes :as attr :refer [defattr]]
   [com.fulcrologic.rad.attributes-options :as ao]
   [com.fulcrologic.rad.form-options :as fo]
   [com.fulcrologic.rad.report-options :as ro]
   [com.fulcrologic.rad.statechart.application :as rad-app]
   [com.fulcrologic.rad.statechart.form :as form]
   [com.fulcrologic.rad.statechart.report :as report]
   [com.fulcrologic.rad.statechart.session :as session]
   [com.fulcrologic.statecharts.chart :refer [statechart]]
   [com.fulcrologic.statecharts.integration.fulcro :as scf]
   [com.fulcrologic.statecharts.integration.fulcro.routing :as scr]
   [fulcro-spec.core :refer [=> assertions component specification]]))

;; ===== Harness =====

(defn new-app
  "Returns a RAD app with synchronous transactions, and an atom of the unanswered requests, oldest first."
  []
  (let [requests (atom [])
        app      (stx/with-synchronous-transactions
                   (rad-app/fulcro-rad-app
                     {:remotes {:remote {:transmit! (fn [_ send-node] (swap! requests conj send-node))}}}))]
    (rad-app/install-statecharts! app {:event-loop? :immediate})
    {:app app :requests requests}))

(defn request
  "The oldest unanswered request, as an EQL AST node."
  [{:keys [requests]}]
  (-> @requests first ::txn/ast :children first))

(defn answer!
  "Answers the oldest unanswered load with `value`."
  [{:keys [requests] :as env} value]
  (let [{::txn/keys [result-handler]} (first @requests)
        k (:key (request env))]
    (swap! requests subvec 1)
    (result-handler {:status-code 200 :body {k value}})))

;; ===== Two forms on screen =====

(defattr part-number :part/number :string {ao/identity? true})
(defattr part-name :part/name :string {ao/identities #{:part/number}})

(form/defsc-form PartForm [this props]
  {fo/id         part-number
   fo/attributes [part-name]})

(defn send-to-form!
  "Sends `event` to the session that the library recorded for the form of part `n`, as form/save! and form/undo-all! do."
  [{:keys [app]} n event data]
  (scf/send! app (get-in (app/current-state app) [::form/form-session-ids [:part/number n]]) event data))

(defn rename! [env n]
  (send-to-form! env n :event/attribute-changed
    {::attr/qualified-key :part/name
     :form-ident          [:part/number n]
     :form-key            (comp/class->registry-key PartForm)
     :value               (str "new " n)}))

(defn saved
  "The record and the changes in the save that is sent to the server."
  [env]
  (-> (request env) :params (select-keys [:com.fulcrologic.rad.form/id :com.fulcrologic.rad.form/delta])))

(defn two-edited-forms
  "Opens a form on part `a`, then one on part `b`, and renames both parts."
  [a b]
  (let [{:keys [app] :as env} (new-app)]
    (doseq [n [a b]]
      (form/start-form! app n PartForm)
      (answer! env {:part/number n :part/name (str "old " n)}))
    (rename! env a)
    (rename! env b)
    env))

(defn save-first
  "What the server receives when the user saves only the form of part `a`."
  [a b]
  (let [env (two-edited-forms a b)]
    (send-to-form! env a :event/save {})
    (saved env)))

(defn undo-first
  "The names of parts `a` and `b` after the user undoes only the form of part `a`."
  [a b]
  (let [{:keys [app] :as env} (two-edited-forms a b)]
    (send-to-form! env a :event/reset {})
    (mapv #(get-in (app/current-state app) [:part/number % :part/name]) [a b])))

(defn save-of [n]
  {:com.fulcrologic.rad.form/id    n
   :com.fulcrologic.rad.form/delta {[:part/number n] {:part/name {:before (str "old " n) :after (str "new " n)}}}})

(specification "Saving one of two open forms sends the part that the user saved"
  (component "CONTROL: GIVEN edited forms on parts 1-23 and 4-56, WHEN the user saves 1-23"
    (assertions
      "THEN the server receives 1-23 with its new name"
      (save-first "1-23" "4-56") => (save-of "1-23")))
  (component "PROVE: GIVEN edited forms on parts 1-23 and 12-3, WHEN the user saves 1-23"
    (assertions
      "THEN the server receives 1-23 with its new name"
      (save-first "1-23" "12-3") => (save-of "1-23"))))

(specification "Undoing one of two open forms changes only the part that the user undid"
  (component "CONTROL: GIVEN edited forms on parts 1-23 and 4-56, WHEN the user undoes 1-23"
    (assertions
      "THEN 1-23 gets its old name back, and the other part keeps its new name"
      (undo-first "1-23" "4-56") => ["old 1-23" "new 4-56"]))
  (component "PROVE: GIVEN edited forms on parts 1-23 and 12-3, WHEN the user undoes 1-23"
    (assertions
      "THEN 1-23 gets its old name back, and the other part keeps its new name"
      (undo-first "1-23" "12-3") => ["old 1-23" "new 12-3"])))

;; ===== A routed form and an embedded form =====

(defsc Routes [this props]
  {:query                   [:ui/placeholder]
   :preserve-dynamic-query? true
   :initial-state           {}
   :ident                   (fn [] [:component/id ::Routes])})

(defsc Root [this props]
  {:query         [{:ui/routes (comp/get-query Routes)}]
   :initial-state {:ui/routes {}}})

;; The first route is entered at startup, so it must not be a form.
(defsc Landing [this props]
  {:query         [:ui/placeholder]
   :initial-state {}
   :ident         (fn [] [:component/id ::Landing])})

(def routing-chart
  (statechart {:initial :state/route-root}
    (scr/routing-regions
      (scr/routes {:id :state/root :routing/root ::Routes}
        (scr/rstate {:route/target ::Landing})
        (form/form-route-state {:route/target ::PartForm})))))

(defn route-to-part!
  "Routes to the form of part `n` and answers its load. Returns the session id that the library recorded for it."
  [{:keys [app] :as env} n]
  (scr/route-to! app ::PartForm {:id n})
  (answer! env {:part/number n :part/name (str "old " n)})
  (get-in (app/current-state app) [::form/form-session-ids [:part/number n]]))

(defn routed-and-embedded
  "Routes to the form of part `routed` and embeds a form on part `embedded` with start-form!. Renames both parts, then
   sends `event` to the routed form."
  [routed embedded event]
  (let [{:keys [app] :as env} (new-app)]
    (app/set-root! app Root {:initialize-state? true})
    (rad-app/start-routing! app routing-chart)
    (route-to-part! env routed)
    (form/start-form! app embedded PartForm)
    (answer! env {:part/number embedded :part/name (str "old " embedded)})
    (rename! env routed)
    (rename! env embedded)
    (send-to-form! env routed event {})
    env))

(defn names [{:keys [app]} & ns]
  (mapv #(get-in (app/current-state app) [:part/number % :part/name]) ns))

;; CONTROL: these work with the bug too, because a routed form gets a generated session id.
(specification "CONTROL: GIVEN a routed form on part 1-23 and an embedded form on part 12-3, both edited"
  (assertions
    "WHEN the user saves the routed form, THEN the server receives 1-23 with its new name"
    (saved (routed-and-embedded "1-23" "12-3" :event/save)) => (save-of "1-23")
    "WHEN the user undoes the routed form, THEN only 1-23 gets its old name back"
    (names (routed-and-embedded "1-23" "12-3" :event/reset) "1-23" "12-3") => ["old 1-23" "new 12-3"]))

(specification "CONTROL: GIVEN the user is on the form of part 1-23, WHEN the user routes to part 12-3"
  (let [{:keys [app] :as env} (new-app)]
    (app/set-root! app Root {:initialize-state? true})
    (rad-app/start-routing! app routing-chart)
    (let [session-1 (route-to-part! env "1-23")
          session-2 (route-to-part! env "12-3")]
      (assertions
        "THEN both forms got a session"
        (mapv some? [session-1 session-2]) => [true true]
        "THEN the sessions differ"
        (not= session-1 session-2) => true
        "THEN the form of 12-3 is ready to edit"
        (contains? (scf/current-configuration app session-2) :state/editing) => true))))

;; ===== Two reports =====

(defn report-on [k source]
  (report/report k {ro/columns          [part-name]
                    ro/row-pk           part-number
                    ro/source-attribute source
                    ro/run-on-mount?    true}))

(def ByDay (report-on ::by-day :parts/by-day))
(def ByWeek (report-on ::by-week :parts/by-week))
(def Byday (report-on ::byday :parts/on-bydays))

(defn sources-loaded
  "What is loaded when the two reports are started, one after the other. Fulcro sends the second load only after the
   first is answered, so this answers each one."
  [Report-1 Report-2]
  (let [{:keys [app requests] :as env} (new-app)]
    (report/start-report! app Report-1)
    (report/start-report! app Report-2)
    (loop [sources []]
      (if (seq @requests)
        (let [source (:key (request env))]
          (answer! env [])
          (recur (conj sources source)))
        sources))))

(specification "Starting two reports loads both"
  (component "CONTROL: GIVEN reports named by-day and by-week, WHEN both are started"
    (assertions
      "THEN each one loads its own rows"
      (sources-loaded ByDay ByWeek) => [:parts/by-day :parts/by-week]))
  (component "PROVE: GIVEN reports named by-day and byday, WHEN both are started"
    (assertions
      "THEN each one loads its own rows"
      (sources-loaded ByDay Byday) => [:parts/by-day :parts/on-bydays])))

;; ===== Every pair of short ids =====

(defn words
  "Every string of 1 to `n` characters from `alphabet`."
  [alphabet n]
  (->> (iterate (fn [ws] (for [w ws c alphabet] (str w c))) [""])
    (rest) (take n) (apply concat) vec))

(defn sessions-lost
  "How many of `idents` (all different) don't get a session id of their own."
  [idents]
  (assert (apply distinct? idents))
  (- (count idents) (count (into #{} (map session/ident->session-id) idents))))

(defn parts [ids] (mapv #(vector :part/number %) ids))

(defn uuids [n]
  (mapv (fn [i] #?(:clj  (java.util.UUID. (* i 7919) i)
                   :cljs (uuid (str "00000000-0000-4000-8000-" (subs (str (+ 1000000000000 i)) 1)))))
    (range n)))

(specification "GIVEN many different ids, WHEN each gets a session id, THEN no two session ids are the same"
  (component "CONTROL: ids made only of letters and digits, and UUIDs"
    (assertions
      "all 1,092 strings of 1 to 6 characters from a, B and 1"
      (sessions-lost (parts (words "aB1" 6))) => 0
      "1,000 UUIDs"
      (sessions-lost (parts (uuids 1000))) => 0
      "the numbers 0 to 1,000"
      (sessions-lost (parts (range 0 1001))) => 0))
  (component "PROVE: ids with punctuation, a minus sign or non-Latin characters, and ids of different types that look alike"
    (assertions
      "all 1,364 strings of 1 to 5 characters from a, 1, - and _"
      (sessions-lost (parts (words "a1-_" 5))) => 0
      "all 340 strings of 1 to 4 characters from four Japanese characters"
      (sessions-lost (parts (words "東京大阪" 4))) => 0
      "all 340 keywords with names of 1 to 4 characters from a, b, - and ."
      (sessions-lost (parts (map #(keyword "x" %) (words "ab-." 4)))) => 0
      "the numbers -1,000 to 1,000"
      (sessions-lost (parts (range -1000 1001))) => 0
      "the numbers 0 to 100, and the same digits as strings"
      (sessions-lost (parts (into (vec (range 101)) (map str) (range 101)))) => 0
      "all 196 id keys with a namespace and a name of 1 to 3 characters from a and _"
      (sessions-lost (for [n (words "a_" 3) k (words "a_" 3)] [(keyword n k) 1])) => 0
      "all 340 strings of 1 to 4 characters from -, _, 4 and 5"
      (sessions-lost (parts (words "-_45" 4))) => 0))
  ;; These pass with the bug too. Each one fails for a fix that encodes characters ambiguously. 45 is the code of -,
  ;; 445 of ƽ and 451 of ǃ.
  (component "GUARD: ids that look like the encoded form of another id"
    (assertions
      "-1 and the character with code 451"
      (sessions-lost (parts ["-1" "\u01c3"])) => 0
      "4- and the character with code 445"
      (sessions-lost (parts ["4-" "\u01bd"])) => 0
      "the number 42 and a keyword named 42"
      (sessions-lost (parts [42 (keyword "42")])) => 0)))
