(ns com.fulcrologic.rad.statechart.server-paginated-resume-spec
  "RULE: when the user comes back to a server-paginated report, every page and the page count come from the current
   filter and the current data on the server. Nothing is left over from the previous visit.

   The example is a list of invoices with a status filter, and 2 invoices per page.

   How to read the specs:

   * CONTROL - works with or without the bug, which shows that the test itself is sound.
   * PROVE - fails with the bug.
   * GUARD - works with the bug, and fails for a fix that stops caching pages.

   The chart, expressions and Fulcro state are real. The server and the clock are faked. The server filters and pages
   its invoices as each request asks, and sends the total only when the request asks for it."
  (:require
   [com.fulcrologic.fulcro.algorithms.tx-processing :as txn]
   [com.fulcrologic.fulcro.algorithms.tx-processing.synchronous-tx-processing :as stx]
   [com.fulcrologic.fulcro.application :as app]
   [com.fulcrologic.fulcro.components :as comp]
   [com.fulcrologic.rad.attributes :refer [defattr]]
   [com.fulcrologic.rad.attributes-options :as ao]
   [com.fulcrologic.rad.report-options :as ro]
   [com.fulcrologic.rad.statechart.application :as rad-app]
   [com.fulcrologic.rad.statechart.report :as report]
   [com.fulcrologic.rad.statechart.report-options :as sro]
   [com.fulcrologic.rad.statechart.server-paginated-report :as spr]
   [com.fulcrologic.rad.statechart.session :as session]
   [com.fulcrologic.rad.type-support.date-time :as dt]
   [com.fulcrologic.statecharts.integration.fulcro :as scf]
   [fulcro-spec.core :refer [=> assertions specification]]))

;; ===== Model =====

(defattr invoice-id :invoice/id :string {ao/identity? true})

(def InvoiceReport
  (report/report ::InvoiceReport
    {ro/columns              [invoice-id]
     ro/row-pk               invoice-id
     ro/source-attribute     :all/invoices
     ro/page-size            2
     ro/run-on-mount?        true
     ro/controls             {:status {:type :string :label "Status"}}
     spr/point-in-time-view? true
     sro/statechart          spr/server-paginated-report-statechart}))

;; ===== Harness =====

(def invoices
  "What the server has: 2 pages of open invoices, and 3 pages of paid ones."
  {:open ["open-1" "open-2" "open-3" "open-4"]
   :paid ["paid-1" "paid-2" "paid-3" "paid-4" "paid-5"]})

(defn- at-second [s] #?(:clj (java.util.Date. (long (* 1000 s))) :cljs (js/Date. (* 1000 s))))

(def second-now "The fake clock." (atom 0))

(defn new-app
  "An app whose server has `invoices`. Also has `:server`, an atom of those invoices, and `:requests`, an atom of the
   parameters of each request."
  []
  (let [server   (atom invoices)
        requests (atom [])
        pending  (atom [])
        answer!  (fn [{::txn/keys [ast result-handler]}]
                   (let [{:keys [status] :as params} (-> ast :children first :params)
                         {:keys [offset limit include-total?]} (:indexed-access/options params)
                         matching (get @server status)]
                     (swap! requests conj params)
                     (result-handler
                       {:status-code 200
                        :body        {:all/invoices
                                      (cond-> {:results (mapv (fn [id] {:invoice/id id})
                                                          (take limit (drop offset matching)))}
                                        include-total? (assoc :total (count matching)))}})))
        app      (stx/with-synchronous-transactions
                   (rad-app/fulcro-rad-app {:remotes {:remote {:transmit! (fn [_ send-node] (swap! pending conj send-node))}}}))]
    (rad-app/install-statecharts! app {:event-loop? :immediate})
    {:app      app
     :server   server
     :requests requests
     :answer!  (fn []
                 (let [nodes @pending]
                   (reset! pending [])
                   (run! answer! nodes)))}))

(def report-ident (comp/get-ident InvoiceReport {}))

(defn visit!
  "The user opens the report, or comes back to it, with `route-params`."
  [{:keys [app answer!]} route-params]
  (with-redefs [dt/now (fn [] (at-second @second-now))]
    (spr/start-server-paginated-report! app InvoiceReport {:route-params route-params})
    (answer!)))

(defn send!
  "Sends `event` to the report, and lets the server answer."
  [{:keys [app answer!]} event data]
  (with-redefs [dt/now (fn [] (at-second @second-now))]
    (scf/send! app (session/ident->session-id report-ident) event data)
    (answer!)))

(defn rows
  "The ids of the invoices that the report shows."
  [{:keys [app]}]
  (mapv second (get-in (app/current-state app) (conj report-ident :ui/current-rows))))

(defn page-count [{:keys [app]}]
  (get-in (app/current-state app) (conj report-ident :ui/page-count)))

(defn page
  "The user goes to page `n`. Returns the ids shown there."
  [env n]
  (send! env :event/goto-page {:page n})
  (rows env))

(defn visited
  "An app whose user has opened the report on the open invoices, and has seen pages 1 and 2."
  []
  (reset! second-now 1000)
  (doto (new-app)
    (visit! {:status :open})
    (page 2)))

;; ===== Specs =====

(specification "CONTROL: GIVEN a report that was never opened, WHEN the user opens it on the open invoices"
  (let [env (new-app)]
    (visit! env {:status :open})
    (assertions
      "THEN page 1 shows the first two open invoices"
      (rows env) => ["open-1" "open-2"]
      "THEN page 2 shows the other two"
      (page env 2) => ["open-3" "open-4"]
      "THEN there are 2 pages"
      (page-count env) => 2)))

(specification "CONTROL: GIVEN the user has seen both pages of open invoices, WHEN they come back to the paid invoices"
  (let [env (visited)]
    (visit! env {:status :paid})
    (assertions
      "THEN page 1 shows the first two paid invoices"
      (rows env) => ["paid-1" "paid-2"])))

(specification "CONTROL: GIVEN a new invoice on the server, WHEN the user filters without leaving the report"
  (let [env (visited)]
    (swap! (:server env) update :open #(into ["open-0"] %))
    (send! env :event/filter {})
    (assertions
      "THEN pages 1, 2 and 3 show each open invoice once"
      (mapv #(page env %) [1 2 3]) => [["open-0" "open-1"] ["open-2" "open-3"] ["open-4"]]
      "THEN there are 3 pages"
      (page-count env) => 3)))

(specification "PROVE: GIVEN the user has seen both pages of open invoices, WHEN they come back to the paid invoices"
  (let [env (visited)]
    (visit! env {:status :paid})
    (assertions
      "THEN there are 3 pages, because there are 5 paid invoices"
      (page-count env) => 3
      "THEN page 2 shows paid invoices"
      (page env 2) => ["paid-3" "paid-4"]
      "THEN page 3 shows the last paid invoice"
      (page env 3) => ["paid-5"])))

(specification "PROVE: GIVEN a new invoice on the server, WHEN the user comes back with the same filter"
  (let [env (visited)]
    (swap! (:server env) update :open #(into ["open-0"] %))
    (visit! env {:status :open})
    (assertions
      "THEN pages 1, 2 and 3 show each open invoice once"
      (mapv #(page env %) [1 2 3]) => [["open-0" "open-1"] ["open-2" "open-3"] ["open-4"]]
      "THEN there are 3 pages"
      (page-count env) => 3)))

(specification "PROVE: GIVEN the user has seen both pages of open invoices, WHEN they come back and use the next button"
  (let [env (visited)]
    (visit! env {:status :paid})
    (send! env :event/next-page {})
    (assertions
      "THEN page 2 shows paid invoices"
      (rows env) => ["paid-3" "paid-4"])))

(specification "PROVE: GIVEN the user has seen both pages of open invoices, WHEN they come back to page 2 of the paid ones"
  (let [env (visited)]
    (visit! env {:status :paid :com.fulcrologic.rad.report/current-page 2})
    (assertions
      "THEN page 2 shows paid invoices"
      (rows env) => ["paid-3" "paid-4"])
    (send! env :event/prior-page {})
    (assertions
      "THEN the previous button leads to paid invoices too"
      (rows env) => ["paid-1" "paid-2"])))

(specification "PROVE: GIVEN a report that shows its data as of one moment, WHEN the user comes back at second 2000"
  (let [env (visited)]
    (reset! second-now 2000)
    (reset! (:requests env) [])
    (visit! env {:status :open})
    (reset! second-now 3000)
    (page env 2)
    (assertions
      "THEN pages 1 and 2 are both requested, as of second 2000"
      (mapv (fn [r] (select-keys (:indexed-access/options r) [:offset :point-in-time])) @(:requests env))
      => [{:offset 0 :point-in-time (at-second 2000)}
          {:offset 2 :point-in-time (at-second 2000)}])))

(specification "GUARD: GIVEN the user came back and has seen pages 1 and 2, WHEN they go to both pages again"
  (let [env (visited)]
    (visit! env {:status :paid})
    (page env 2)
    (reset! (:requests env) [])
    (page env 1)
    (page env 2)
    (assertions
      "THEN nothing is requested, because pages seen in this visit are kept"
      (count @(:requests env)) => 0)))
