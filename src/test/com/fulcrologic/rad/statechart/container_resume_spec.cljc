(ns com.fulcrologic.rad.statechart.container-resume-spec
  "RULE: when the user comes back to a container, each control takes its value from the route. Without a route value it
   keeps the value the user chose, unless it has `:retain? false`. Otherwise it takes its default. This is what
   `ro/controls` documents for `:retain?`, and what a report on its own already does.

   The example is a dashboard container with an invoice report. The report has a status filter with default \"open\".

   How to read the specs:

   * CONTROL - works with or without the bug, which shows that the test itself is sound.
   * PROVE - fails with the bug.
   * GUARD - works with the bug, and fails for a fix that keeps too much.

   The charts, expressions and Fulcro state are real. The server and the clock are faked. The server returns the
   invoices with the requested status, and the report loads again on every visit."
  (:require
   [com.fulcrologic.fulcro.algorithms.tx-processing :as txn]
   [com.fulcrologic.fulcro.algorithms.tx-processing.synchronous-tx-processing :as stx]
   [com.fulcrologic.fulcro.application :as app]
   [com.fulcrologic.fulcro.components :as comp]
   [com.fulcrologic.rad.attributes :refer [defattr]]
   [com.fulcrologic.rad.attributes-options :as ao]
   [com.fulcrologic.rad.control :as-alias control]
   [com.fulcrologic.rad.report-options :as ro]
   [com.fulcrologic.rad.statechart.application :as rad-app]
   [com.fulcrologic.rad.statechart.container :as container]
   [com.fulcrologic.rad.statechart.container-options :as co]
   [com.fulcrologic.rad.statechart.report :as report]
   [com.fulcrologic.rad.type-support.date-time :as dt]
   [fulcro-spec.core :refer [=> assertions specification]]))

;; ===== Model =====

(defattr invoice-id :invoice/id :string {ao/identity? true})

(def InvoiceReport
  (report/report ::InvoiceReport
    {ro/columns          [invoice-id]
     ro/row-pk           invoice-id
     ro/source-attribute :all/invoices
     ro/run-on-mount?    true
     ro/controls         {:status      {:type :string :default-value "open"}
                          :show-notes? {:type :boolean :default-value true}}}))

(container/defsc-container Dashboard [this props]
  {co/children        {:invoices InvoiceReport}
   ::control/controls {:period {:type :string :default-value "month"}
                      ;; Not in the report, because the report would reset it itself.
                       :search {:type :string :default-value "" :retain? false}}})

;; ===== Harness =====

(def invoices {"open" ["open-1"] "paid" ["paid-1"] "late" ["late-1"]})

(defn new-app
  "An app whose server has `invoices`. `:answer!` lets the server answer the waiting requests."
  []
  (let [pending (atom [])
        app     (stx/with-synchronous-transactions
                  (rad-app/fulcro-rad-app
                    {:remotes {:remote {:transmit! (fn [_ send-node] (swap! pending conj send-node))}}}))]
    (rad-app/install-statecharts! app {:event-loop? :immediate})
    {:app     app
     :now     (atom 1000)
     :answer! (fn []
                (let [nodes @pending]
                  (reset! pending [])
                  (doseq [{::txn/keys [ast result-handler]} nodes]
                    (let [status (-> ast :children first :params :status)]
                      (result-handler
                        {:status-code 200
                         :body        {:all/invoices (mapv (fn [id] {:invoice/id id}) (get invoices status))}})))))}))

(defn visit!
  "The user opens `Screen`, or comes back to it a minute later, with `route-params`."
  [{:keys [app now answer!]} Screen route-params]
  (swap! now + 60)
  (with-redefs [dt/now (fn [] #?(:clj (java.util.Date. (long (* 1000 @now))) :cljs (js/Date. (* 1000 @now))))]
    (if (= Screen Dashboard)
      (container/start-container! app Dashboard {:route-params route-params})
      (report/start-report! app Screen {:route-params route-params}))
    (answer!)))

(defn choose! [{:keys [app]} control value]
  (swap! (::app/state-atom app) assoc-in [::control/id control ::control/value] value))

(defn value [{:keys [app]} control]
  (get-in (app/current-state app) [::control/id control ::control/value]))

(defn rows
  "The ids of the invoices that the report shows, in the dashboard unless `ident` is given."
  ([env] (rows env (comp/get-ident InvoiceReport {:com.fulcrologic.rad.report/id :invoices})))
  ([{:keys [app]} ident]
   (mapv second (get-in (app/current-state app) (conj ident :ui/current-rows)))))

(defn opened
  "An app whose user has opened the dashboard."
  []
  (doto (new-app) (visit! Dashboard {})))

;; ===== Specs =====

(specification "CONTROL: GIVEN a dashboard that was never opened, WHEN the user opens it"
  (let [env (opened)]
    (assertions
      "THEN each control has its default"
      (mapv #(value env %) [:status :show-notes? :search :period]) => ["open" true "" "month"]
      "THEN the report shows the open invoices"
      (rows env) => ["open-1"])))

(specification "CONTROL: GIVEN the user changed no control, WHEN they come back to the dashboard"
  (let [env (opened)]
    (visit! env Dashboard {})
    (assertions
      "THEN the filter is still the default"
      (value env :status) => "open"
      "THEN the report shows the open invoices"
      (rows env) => ["open-1"])))

(specification "CONTROL: GIVEN the user chose \"paid\", WHEN they come back through a link for \"late\""
  (let [env (opened)]
    (choose! env :status "paid")
    (visit! env Dashboard {:status "late"})
    (assertions
      "THEN the filter is \"late\", because the route wins"
      (value env :status) => "late"
      "THEN the report shows the late invoices"
      (rows env) => ["late-1"])))

(specification "CONTROL: GIVEN the same report without a container, WHEN the user chose \"paid\" and comes back"
  (let [env (new-app)]
    (visit! env InvoiceReport {})
    (choose! env :status "paid")
    (visit! env InvoiceReport {})
    (assertions
      "THEN the filter is still \"paid\""
      (value env :status) => "paid"
      "THEN the report shows the paid invoices"
      (rows env (comp/get-ident InvoiceReport {})) => ["paid-1"])))

(specification "PROVE: GIVEN the user chose \"paid\" in the dashboard, WHEN they come back"
  (let [env (opened)]
    (choose! env :status "paid")
    (visit! env Dashboard {})
    (assertions
      "THEN the filter is still \"paid\""
      (value env :status) => "paid"
      "THEN the report shows the paid invoices"
      (rows env) => ["paid-1"])))

(specification "PROVE: GIVEN the user switched a control off that is on by default, WHEN they come back"
  (let [env (opened)]
    (choose! env :show-notes? false)
    (visit! env Dashboard {})
    (assertions
      "THEN it is still off"
      (value env :show-notes?) => false)))

(specification "PROVE: GIVEN the user changed a control of the dashboard itself, WHEN they come back"
  (let [env (opened)]
    (choose! env :period "year")
    (visit! env Dashboard {})
    (assertions
      "THEN it keeps the user's value"
      (value env :period) => "year")))

(specification "GUARD: GIVEN the user changed a control that has `:retain? false`, WHEN they come back"
  (let [env (opened)]
    (choose! env :search "acme")
    (visit! env Dashboard {})
    (assertions
      "THEN it has its default again"
      (value env :search) => "")))

(specification "GUARD: GIVEN a control that is on, WHEN the user comes back through a link that switches it off"
  (let [env (opened)]
    (visit! env Dashboard {:show-notes? false})
    (assertions
      "THEN it is off, because false is a route value too"
      (value env :show-notes?) => false)))
