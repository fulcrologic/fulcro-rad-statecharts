(ns com.fulcrologic.rad.statechart.form-saved-trigger-spec
  "RULE: when a form's own `:saved` trigger changes fields after a successful save, those changes count as saved. The form
   has no unsaved changes, and the user can leave it. One exception: a new record that the trigger adds is unsaved,
   because the server doesn't have it.

   The example is an account form with an email, a password, an address (a to-one subform) and phones (a to-many
   subform). The app clears the password box after each save.

   How to read the specs:

   * CONTROL - works with or without the bug, which shows that the test itself is sound.
   * PROVE - fails with the bug.
   * GUARD - works with the bug, and fails for a fix that counts too much as saved.

   The charts, expressions, routing and Fulcro state are real. Only the server is faked: it stores what each save sends,
   gives new records an id, and answers with what it has stored, except for the password."
  (:require
   [clojure.walk :as walk]
   [com.fulcrologic.fulcro.algorithms.form-state :as fs]
   [com.fulcrologic.fulcro.algorithms.normalized-state :as fns]
   [com.fulcrologic.fulcro.algorithms.tempid :as tempid]
   [com.fulcrologic.fulcro.algorithms.tx-processing :as txn]
   [com.fulcrologic.fulcro.algorithms.tx-processing.synchronous-tx-processing :as stx]
   [com.fulcrologic.fulcro.application :as app]
   [com.fulcrologic.fulcro.components :as comp :refer [defsc]]
   [com.fulcrologic.rad.attributes :as attr :refer [defattr]]
   [com.fulcrologic.rad.attributes-options :as ao]
   [com.fulcrologic.rad.form-options :as fo]
   [com.fulcrologic.rad.statechart.application :as rad-app]
   [com.fulcrologic.rad.statechart.form :as form]
   [com.fulcrologic.rad.statechart.form-options :as sfo]
   [com.fulcrologic.statecharts.chart :refer [statechart]]
   [com.fulcrologic.statecharts.integration.fulcro :as scf]
   [com.fulcrologic.statecharts.integration.fulcro.operations :as fops]
   [com.fulcrologic.statecharts.integration.fulcro.routing :as scr]
   [fulcro-spec.core :refer [=> assertions specification]]))

;; ===== Model =====

(defattr address-id :address/id :string {ao/identity? true})
(defattr address-status :address/status :string {ao/identities #{:address/id}})
(defattr phone-id :phone/id :string {ao/identity? true})
(defattr phone-status :phone/status :string {ao/identities #{:phone/id}})
(defattr account-id :account/id :string {ao/identity? true})
(defattr email :account/email :string {ao/identities #{:account/id}})
(defattr password :account/password :string {ao/identities #{:account/id}})
(defattr address :account/address :ref {ao/identities #{:account/id} ao/target :address/id ao/cardinality :one})
(defattr phones :account/phones :ref {ao/identities #{:account/id} ao/target :phone/id ao/cardinality :many})

(form/defsc-form AddressForm [this props]
  {fo/id address-id fo/attributes [address-status] fo/default-values {:address/status "checked"}})

(form/defsc-form PhoneForm [this props]
  {fo/id phone-id fo/attributes [phone-status] fo/default-values {:phone/status "checked"}})

(def ^:dynamic *trigger*
  "What the form's trigger does: a function of the Fulcro state and the ident of the account."
  nil)

(form/defsc-form AccountForm [this props]
  {fo/id             account-id
   fo/attributes     [email password address phones]
   fo/default-values {:account/email "" :account/password "" :account/address {} :account/phones [{} {}]}
   fo/subforms       {:account/address {fo/ui AddressForm} :account/phones {fo/ui PhoneForm}}
   sfo/triggers      {:saved (fn [_env _data ident] (when *trigger* [(fops/apply-action *trigger* ident)]))}})

(defn clear-password [state-map account]
  (assoc-in state-map (conj account :account/password) ""))

(defn uncheck-address [state-map account]
  (assoc-in state-map (conj (get-in state-map (conj account :account/address)) :address/status) "unchecked"))

(defn uncheck-phones [state-map account]
  (reduce (fn [s phone] (assoc-in s (conj phone :phone/status) "unchecked"))
    state-map
    (get-in state-map (conj account :account/phones))))

(defn remove-first-phone [state-map account]
  (update-in state-map (conj account :account/phones) (comp vec rest)))

(defn add-phone [state-map account]
  (let [id (tempid/tempid)]
    (-> state-map
      (assoc-in [:phone/id id] {:phone/id id :phone/status "added"})
      (update-in (conj account :account/phones) conj [:phone/id id])
      (fs/add-form-config* PhoneForm [:phone/id id]))))

(defn show-message [state-map account]
  (assoc-in state-map (conj account :ui/message) "Saved!"))

(defn count-saves [state-map account]
  (let [n (inc (get state-map ::saves 0))]
    (-> state-map (assoc ::saves n) (assoc-in (conj account :account/password) (str "saved " n " times")))))

;; ===== Server =====

(def initial-db
  {[:account/id "ana"] {:account/id       "ana"
                        :account/email    "ana@mail.com"
                        :account/password "old-pass"
                        :account/address  [:address/id "a1"]
                        :account/phones   [[:phone/id "p1"] [:phone/id "p2"]]}
   [:address/id "a1"]  {:address/id "a1" :address/status "checked"}
   [:phone/id "p1"]    {:phone/id "p1" :phone/status "checked"}
   [:phone/id "p2"]    {:phone/id "p2" :phone/status "checked"}})

(defn tree
  "The entity at `ident` in `db`, with its children in place."
  [db ident]
  (update-vals (get db ident)
    (fn [v]
      (cond
        (contains? db v) (tree db v)
        (vector? v) (mapv #(tree db %) v)
        :else v))))

(defn store
  "Stores a save's delta. Returns the new db, and the ids given to new records."
  [db delta]
  (let [tempids (into {} (map-indexed (fn [n id] [id (str "new-" (+ n (count db)))]))
                  (filter tempid/tempid? (map second (keys delta))))]
    [(reduce-kv (fn [db [id-key id :as ident] fields]
                  (update db ident merge {id-key id} (update-vals fields :after)))
       db
       (walk/postwalk #(if (tempid/tempid? %) (get tempids % %) %) delta))
     tempids]))

;; ===== Harness =====

(defsc Routes [this props]
  {:query [:ui/placeholder] :preserve-dynamic-query? true :initial-state {} :ident (fn [] [:component/id ::Routes])})

(defsc Root [this props]
  {:query [{:ui/routes (comp/get-query Routes)}] :initial-state {:ui/routes {}}})

(defsc Home [this props]
  {:query [:ui/placeholder] :initial-state {} :ident (fn [] [:component/id ::Home])})

(def routing-chart
  (statechart {:initial :state/route-root}
    (scr/routing-regions
      (scr/routes {:id :state/root :routing/root ::Routes}
        (scr/rstate {:route/target ::Home})
        (form/form-route-state {:route/target ::AccountForm})))))

(defn answer-requests! [{:keys [db pending account refuse?]}]
  (while (seq @pending)
    (let [{::txn/keys [ast result-handler]} (first @pending)
          {:keys [type key dispatch-key params]} (first (:children ast))
          reply (fn [k ident more]
                  (result-handler {:status-code 200
                                   :body        {k (merge (dissoc (tree @db ident) :account/password) more)}}))]
      (swap! pending subvec 1)
      (cond
        (not= :call type) (reply key key nil)
        @refuse? (result-handler {:status-code 500 :body {}})
        :else (let [[new-db tempids] (store @db (:com.fulcrologic.rad.form/delta params))]
                (reset! db new-db)
                (swap! account update 1 #(get tempids % %))
                (reply dispatch-key @account {:tempids tempids}))))))

(defn act!
  "Does `f`, and lets the server answer."
  [{:keys [trigger] :as env} f]
  (binding [*trigger* trigger]
    (f)
    (answer-requests! env))
  env)

(defn open!
  "The user goes to the account form of `id`. After each save, the app does `trigger`."
  [trigger id]
  (let [pending (atom [])
        app     (stx/with-synchronous-transactions
                  (rad-app/fulcro-rad-app
                    {:remotes {:remote {:transmit! (fn [_ send-node] (swap! pending conj send-node))}}}))
        env     {:app     app
                 :trigger trigger
                 :pending pending
                 :db      (atom initial-db)
                 :account (atom [:account/id id])
                 :refuse? (atom false)}]
    (rad-app/install-statecharts! app {:event-loop? :immediate})
    (app/set-root! app Root {:initialize-state? true})
    (rad-app/start-routing! app routing-chart)
    (act! env #(scr/route-to! app ::AccountForm {:id id}))
    (assoc env :session (get-in (app/current-state app) [::form/form-session-ids [:account/id id]]))))

(defn send! [{:keys [app session] :as env} event data]
  (act! env #(scf/send! app session event data)))

(defn type! [{:keys [account] :as env} field value]
  (send! env :event/attribute-changed {::attr/qualified-key field
                                       :form-ident          @account
                                       :form-key            ::AccountForm
                                       :value               value}))

(defn save! [env] (send! env :event/save {}))

(defn props [{:keys [app account]}] (fns/ui->props (app/current-state app) AccountForm @account))
(defn unsaved-changes? [env] (fs/dirty? (props env)))

(defn can-leave?
  "Whether the user gets to the home screen."
  [{:keys [app] :as env}]
  (act! env #(scr/route-to! app ::Home {}))
  (not (scr/route-denied? app)))

(defn server-password [{:keys [db account]}] (get-in @db [@account :account/password]))

(defn statuses
  "The status of the address, and those of the phones, in an account tree."
  [{:account/keys [address phones]}]
  [(:address/status address) (mapv :phone/status phones)])

(defn server-statuses [{:keys [db account]}] (statuses (tree @db @account)))

(defn saved
  "The user opens the account `id`, types a password and saves. Then the app does `trigger`."
  [trigger id]
  (-> (open! trigger id) (type! :account/password "new-pass") (save!)))

(defn after-save [trigger id]
  (let [env (saved trigger id)]
    {:shows (statuses (props env)) :unsaved? (unsaved-changes? env) :can-leave? (can-leave? env)}))

;; ===== Specs: without changes by a trigger =====

(specification "CONTROL: GIVEN a form without a trigger, WHEN the user types a password"
  (let [env (type! (open! nil "ana") :account/password "new-pass")]
    (assertions
      "THEN the form has unsaved changes until the user saves"
      (unsaved-changes? env) => true
      (unsaved-changes? (save! env)) => false
      "THEN the server has the new password"
      (server-password env) => "new-pass"
      "THEN the user can leave after the save"
      (can-leave? env) => true)))

(specification "CONTROL: GIVEN a form without a trigger, WHEN the user types a password and does not save"
  (assertions
    "THEN the user can't leave"
    (can-leave? (type! (open! nil "ana") :account/password "new-pass")) => false))

(specification "CONTROL: GIVEN a trigger that changes something that is not a field, WHEN the user saves"
  (let [{:keys [app account] :as env} (saved show-message "ana")]
    (assertions
      "THEN the trigger ran"
      (get-in (app/current-state app) (conj @account :ui/message)) => "Saved!"
      "THEN the form has no unsaved changes"
      (unsaved-changes? env) => false)))

;; ===== Specs: the trigger changes the account =====

(specification "PROVE: GIVEN an app that clears the password box after a save, WHEN the user saves a new password"
  (let [env (saved clear-password "ana")]
    (assertions
      "THEN the box is empty"
      (:account/password (props env)) => ""
      "THEN the form has no unsaved changes"
      (unsaved-changes? env) => false
      "THEN the user can leave"
      (can-leave? env) => true)))

(specification "PROVE: GIVEN an app that clears the password box after a save, WHEN the user saves twice"
  (assertions
    "THEN the server still has the new password, not an empty one"
    (server-password (save! (saved clear-password "ana"))) => "new-pass"))

(specification "PROVE: GIVEN an app that clears the password box after a save, WHEN the user then saves a new email"
  (let [env (-> (saved clear-password "ana") (type! :account/email "ana@new.com") (save!))]
    (assertions
      "THEN the server has the new email"
      (get-in @(:db env) [[:account/id "ana"] :account/email]) => "ana@new.com"
      "THEN the server still has the new password"
      (server-password env) => "new-pass")))

(specification "PROVE: GIVEN an app that clears the password box after a save, WHEN the user makes a new account"
  (let [env (saved clear-password (tempid/tempid))]
    (assertions
      "THEN the server gave the account an id"
      (tempid/tempid? (second @(:account env))) => false
      "THEN the form has no unsaved changes"
      (unsaved-changes? env) => false
      "THEN the user can leave"
      (can-leave? env) => true)))

(specification "PROVE: GIVEN a trigger that sets a different value after each save, WHEN the user saves three times"
  (let [env (saved count-saves "ana")]
    (assertions
      "THEN the form has no unsaved changes after any of them"
      (unsaved-changes? env) => false
      (unsaved-changes? (save! env)) => false
      (unsaved-changes? (save! env)) => false)))

;; ===== Specs: the trigger changes subforms =====

(specification "PROVE: GIVEN a trigger that changes the address, a to-one subform, WHEN the user saves"
  (let [expected {:shows ["unchecked" ["checked" "checked"]] :unsaved? false :can-leave? true}]
    (assertions
      "THEN an existing account has no unsaved changes, and the user can leave"
      (after-save uncheck-address "ana") => expected
      "THEN a new account has none either"
      (after-save uncheck-address (tempid/tempid)) => expected)))

(specification "PROVE: GIVEN a trigger that changes every phone, a to-many subform, WHEN the user saves"
  (let [expected {:shows ["checked" ["unchecked" "unchecked"]] :unsaved? false :can-leave? true}]
    (assertions
      "THEN an existing account has no unsaved changes, and the user can leave"
      (after-save uncheck-phones "ana") => expected
      "THEN a new account has none either"
      (after-save uncheck-phones (tempid/tempid)) => expected)))

(specification "PROVE: GIVEN a trigger that removes a phone, WHEN the user saves"
  (let [expected {:shows ["checked" ["checked"]] :unsaved? false :can-leave? true}]
    (assertions
      "THEN an existing account has no unsaved changes, and the user can leave"
      (after-save remove-first-phone "ana") => expected
      "THEN a new account has none either"
      (after-save remove-first-phone (tempid/tempid)) => expected)))

;; ===== Specs: what must still count as unsaved =====

(specification "GUARD: GIVEN a trigger that adds a phone as a new record, WHEN the user saves"
  (let [expected {:shows ["checked" ["checked" "checked" "added"]] :unsaved? true :can-leave? false}]
    (assertions
      "THEN the new phone is unsaved, because the server doesn't have it"
      (after-save add-phone "ana") => expected
      "THEN the next save sends it"
      (server-statuses (save! (saved add-phone "ana"))) => ["checked" ["checked" "checked" "added"]])))

(specification "GUARD: GIVEN an app that clears the password box after a save, WHEN the user types again after the save"
  (let [env (type! (saved clear-password "ana") :account/password "third-pass")]
    (assertions
      "THEN the form has unsaved changes"
      (unsaved-changes? env) => true
      "THEN the user can't leave"
      (can-leave? env) => false
      "THEN the next save sends what the user typed"
      (server-password (save! env)) => "third-pass")))

(specification "GUARD: GIVEN an app that clears the password box after a save, WHEN the server refuses the save"
  (let [env (type! (open! clear-password "ana") :account/password "new-pass")]
    (reset! (:refuse? env) true)
    (save! env)
    (assertions
      "THEN the box still has what the user typed"
      (:account/password (props env)) => "new-pass"
      "THEN the form has unsaved changes"
      (unsaved-changes? env) => true
      "THEN the user can't leave"
      (can-leave? env) => false)))
