(ns com.fulcrologic.rad.statechart.form-autocreate-spec
  "RULE: when a form loads, each to-one subform with `autocreate-on-load? true` that the server sent nothing for gets a
   new, empty record. The user can fill it in, and a save sends it.

   The example is a person with a home address and a work address.

   How to read the specs:

   * CONTROL - works with or without the bug, which shows that the test itself is sound.
   * PROVE - fails with the bug.
   * GUARD - works with the bug, and fails for a fix that creates too much.

   The charts, expressions and Fulcro state are real. Only the server is faked."
  (:require
   [com.fulcrologic.fulcro.algorithms.form-state :as fs]
   [com.fulcrologic.fulcro.algorithms.normalized-state :as fns]
   [com.fulcrologic.fulcro.algorithms.tempid :as tempid]
   [com.fulcrologic.fulcro.algorithms.tx-processing :as txn]
   [com.fulcrologic.fulcro.algorithms.tx-processing.synchronous-tx-processing :as stx]
   [com.fulcrologic.fulcro.application :as app]
   [com.fulcrologic.fulcro.components :as comp]
   [com.fulcrologic.rad.attributes :as attr :refer [defattr]]
   [com.fulcrologic.rad.attributes-options :as ao]
   [com.fulcrologic.rad.form-options :as fo]
   [com.fulcrologic.rad.statechart.application :as rad-app]
   [com.fulcrologic.rad.statechart.form :as form]
   [com.fulcrologic.rad.statechart.session :as session]
   [com.fulcrologic.statecharts.integration.fulcro :as scf]
   [fulcro-spec.core :refer [=> assertions component specification]]))

;; ===== Model =====

(defattr address-id :address/id :uuid {ao/identity? true})
(defattr street :address/street :string {ao/identities #{:address/id}})
(defattr country :address/country :string {ao/identities #{:address/id}})
(defattr person-id :person/id :string {ao/identity? true})
(defattr home :person/home :ref {ao/identities #{:person/id} ao/target :address/id ao/cardinality :one})
(defattr work :person/work :ref {ao/identities #{:person/id} ao/target :address/id ao/cardinality :one})
(defattr others :person/others :ref {ao/identities #{:person/id} ao/target :address/id ao/cardinality :many})

(form/defsc-form AddressForm [this props]
  {fo/id             address-id
   fo/attributes     [street country]
   fo/default-values {:address/country "Spain"}})

(def plain {fo/ui AddressForm})
(def autocreate {fo/ui AddressForm :com.fulcrologic.rad.form/autocreate-on-load? true})

(form/defsc-form PlainForm [this props]
  {fo/id         person-id
   fo/attributes [home work]
   fo/subforms   {:person/home plain
                  :person/work plain}})

(form/defsc-form HomeForm [this props]
  {fo/id         person-id
   fo/attributes [home work]
   fo/subforms   {:person/home autocreate
                  :person/work plain}})

(form/defsc-form BothForm [this props]
  {fo/id         person-id
   fo/attributes [home work]
   fo/subforms   {:person/home autocreate
                  :person/work autocreate}})

(form/defsc-form ToManyForm [this props]
  {fo/id         person-id
   fo/attributes [others]
   fo/subforms   {:person/others autocreate}})

;; ===== Harness =====

(def ann [:person/id "ann"])

(defn load-ann
  "Opens `Form` on Ann. The server answers with her id and `sent`."
  [Form sent]
  (let [request (atom nil)
        app     (stx/with-synchronous-transactions
                  (rad-app/fulcro-rad-app
                    {:remotes {:remote {:transmit! (fn [_ send-node] (reset! request send-node))}}}))]
    (rad-app/install-statecharts! app {:event-loop? :immediate})
    (form/start-form! app "ann" Form)
    ((::txn/result-handler @request) {:status-code 200 :body {ann (merge {:person/id "ann"} sent)}})
    {:app app :request request :Form Form}))

(defn ann-props [{:keys [app Form]}]
  (fns/ui->props (app/current-state app) Form ann))

(defn address
  "What the form shows for address `k` of Ann, with `:new` in place of a tempid."
  [env k]
  (let [{:address/keys [id] :as a} (get (ann-props env) k)]
    (when a
      (cond-> (select-keys a [:address/id :address/street :address/country])
        (tempid/tempid? id) (assoc :address/id :new)))))

(defn addresses-in-app [{:keys [app]}]
  (count (:address/id (app/current-state app))))

(defn type-street!
  "The user types a street in address `k`, if the form shows one."
  [{:keys [app] :as env} k value]
  (when-let [id (get-in (ann-props env) [k :address/id])]
    (scf/send! app (session/ident->session-id ann) :event/attribute-changed
      {::attr/qualified-key :address/street
       :form-ident          [:address/id id]
       :form-key            (comp/class->registry-key AddressForm)
       :value               value})))

(defn saved
  "Saves the form. Returns the person that the server receives: for each address that Ann got, what its fields became."
  [{:keys [app request]}]
  (scf/send! app (session/ident->session-id ann) :event/save {})
  (let [delta (-> @request ::txn/ast :children first :params :com.fulcrologic.rad.form/delta)]
    (into {}
      (map (fn [[k {link :after}]] [k (update-vals (get delta link) :after)]))
      (get delta ann))))

(def server-address-id #uuid "ffffffff-ffff-ffff-ffff-000000000001")
(def server-address {:address/id server-address-id :address/street "Main St" :address/country "Peru"})
(def new-address {:address/id :new :address/country "Spain"})

;; ===== Specs =====

(specification "CONTROL: GIVEN a form without autocreate, WHEN it loads a person without addresses"
  (let [env (load-ann PlainForm {})]
    (assertions
      "THEN it shows no home address"
      (address env :person/home) => nil
      "THEN no address is created"
      (addresses-in-app env) => 0)))

(specification "CONTROL: GIVEN a form with autocreate for the home address, WHEN the server sends a home address"
  (let [env (load-ann HomeForm {:person/home server-address})]
    (assertions
      "THEN it shows the address that the server sent"
      (address env :person/home) => server-address
      "THEN no other address is created"
      (addresses-in-app env) => 1
      "THEN the form has no unsaved changes"
      (fs/dirty? (ann-props env)) => false)))

(specification "PROVE: GIVEN a form with autocreate for the home address, WHEN the server sends no address"
  (let [env (load-ann HomeForm {})]
    (assertions
      "THEN it shows a new home address with its default values"
      (address env :person/home) => new-address
      "THEN it shows no work address, because that one has no autocreate"
      (address env :person/work) => nil
      "THEN exactly one address is created"
      (addresses-in-app env) => 1)))

(specification "PROVE: GIVEN a new home address that was created on load, WHEN the user types a street and saves"
  (let [env (load-ann HomeForm {})]
    (type-street! env :person/home "Elm St")
    (assertions
      "THEN the form shows the street"
      (:address/street (address env :person/home)) => "Elm St"
      "THEN the server receives the new address as Ann's home address, with its street and default country"
      (saved env) => {:person/home {:address/street "Elm St" :address/country "Spain"}})))

(specification "PROVE: GIVEN a form with autocreate for both addresses, WHEN the server sends neither"
  (let [env (load-ann BothForm {})]
    (type-street! env :person/home "Elm St")
    (type-street! env :person/work "Oak St")
    (assertions
      "THEN each one is an address of its own"
      (saved env) => {:person/home {:address/street "Elm St" :address/country "Spain"}
                      :person/work {:address/street "Oak St" :address/country "Spain"}})))

(specification "PROVE: GIVEN a form with autocreate for both addresses, WHEN the server sends only the work address"
  (let [env (load-ann BothForm {:person/work server-address})]
    (assertions
      "THEN the home address is new"
      (address env :person/home) => new-address
      "THEN the work address is the one that the server sent"
      (address env :person/work) => server-address)))

(specification "GUARD: GIVEN autocreate on a to-many subform, WHEN the server sends nothing for it"
  (let [env (load-ann ToManyForm {})]
    (assertions
      "THEN nothing is created, because the option is only for to-one subforms"
      (addresses-in-app env) => 0
      (:person/others (ann-props env)) => nil)))
