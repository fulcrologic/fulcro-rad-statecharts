(ns com.fulcrologic.rad.statechart.form
  "Consolidated RAD form namespace. Contains form public API, expression functions,
   statechart definition, chart fragments, and routing helpers.

   Rendering, for plugin authors:

   * Register `render-element` methods (this namespace's own multimethod) for the standard layout:
     `[:form-container style]`, `[:form-body-container style]` and `[:ref-container style]`, with `:default` as the
     style for the default look.
   * Register `fr/render-field` methods for specific `[type style]` values (e.g. `[:string :default]`), and
     `fr/render-form`/`fr/render-header`/... methods for specific dispatch values (`[id-key style]`) when a form
     needs custom rendering.
   * Never register `:default` on the upstream `fr/*` multimethods (`com.fulcrologic.rad.form-render`). Upstream
     `com.fulcrologic.rad.form` registers its own `:default`s for its map-based registry, it is loaded on every
     full-stack JVM, and the last namespace loaded wins, so a plugin `:default` would break either legacy UISM forms
     or itself depending on load order.

   This namespace registers no `:default` on `fr/*` either. `render-layout` and `render-field` dispatch the way
   `fr/render-form`/`fr/render-field` do, use a plugin's specific method when one exists, and otherwise fall back to
   `(render-element env :form-container)` and `default-render-field`, never to the multimethods' `:default`
   (`specific-render-method`). Call `render-field`/`render-input` (not `fr/render-field`) from plugin code so the same
   fallback applies."
  #?(:cljs (:require-macros [com.fulcrologic.rad.statechart.form]))
  (:require
    ;; Compile-time error reporting via macro-support's injectable `*macro-error*` (bound below in
    ;; the macro to cljs.analyzer/error on :clj for located errors, ex-info on :bb). babashka can't
    ;; load the cljs compiler, so it omits cljs.analyzer entirely. :cljs needs neither (macro code
    ;; is :clj-only).
   #?@(:bb  [[com.fulcrologic.fulcro.algorithms.macro-support :as ms]]
       :clj [[cljs.analyzer :as ana]
             [com.fulcrologic.fulcro.algorithms.macro-support :as ms]])
   [clojure.set :as set]
   [clojure.spec.alpha :as s]
   [com.fulcrologic.fulcro-i18n.i18n :refer [tr]]
   [com.fulcrologic.fulcro.algorithms.form-state :as fs]
   [com.fulcrologic.fulcro.algorithms.lambda :as lambda]
   [com.fulcrologic.fulcro.algorithms.merge :as merge]
   [com.fulcrologic.fulcro.algorithms.normalized-state :as fns]
   [com.fulcrologic.fulcro.algorithms.tempid :as tempid]
   [com.fulcrologic.fulcro.components :as comp]
   [com.fulcrologic.fulcro.mutations :as m]
   [com.fulcrologic.fulcro.raw.application :as raw.app]
   [com.fulcrologic.fulcro.raw.components :as rc]
   [com.fulcrologic.guardrails.core :refer [=> >def >defn]]
   [com.fulcrologic.rad.attributes :as attr]
   [com.fulcrologic.rad.attributes-options :as ao]
   [com.fulcrologic.rad.errors :refer [required! warn-once!]]
   [com.fulcrologic.rad.form :as-alias form]
   [com.fulcrologic.rad.form-options :as fo]
   [com.fulcrologic.rad.form-render :as fr]
   [com.fulcrologic.rad.form-render-options :as fro]
   [com.fulcrologic.rad.form.impl :as form-impl]
   [com.fulcrologic.rad.options-util :as opts :refer [?!]]
   [com.fulcrologic.rad.picker-options :as po]
   [com.fulcrologic.rad.statechart.control :as control]
   [com.fulcrologic.rad.statechart.form-options :as sfo]
   [com.fulcrologic.rad.statechart.session :as sc.session]
   [com.fulcrologic.statecharts :as sc]
   [com.fulcrologic.statecharts.chart :refer [statechart]]
   [com.fulcrologic.statecharts.convenience :refer [handle on]]
   [com.fulcrologic.statecharts.data-model.operations :as ops]
   [com.fulcrologic.statecharts.elements :refer [data-model entry-fn exit-fn final on-entry script state transition]]
   [com.fulcrologic.statecharts.integration.fulcro :as scf]
   [com.fulcrologic.statecharts.integration.fulcro.operations :as fops]
   [com.fulcrologic.statecharts.integration.fulcro.routing :as scr]
   [com.fulcrologic.statecharts.integration.fulcro.routing-options :as sfro]
   [edn-query-language.core :as eql]
   [com.fulcrologic.fulcro.algorithms.core :as core]
   [taoensso.timbre :as log]))

(declare valid? invalid? cancel! undo-all! save! render-field rendering-env
  default-state optional-fields mark-fields-complete* form-key->attribute form-chart)

(defn resolve-form-session-id
  "Returns the statechart session id of the running form whose ident is `form-ident`, reading the current state of
   `app-or-instance` (a Fulcro app or any component instance).

   Routed forms (`form-route-state`) run as `scr/istate` invocations with generated session ids, which the form
   chart records under `[::form-session-ids form-ident]` on startup. Use this function (never
   `sc.session/ident->session-id`) to address a routed form, e.g. `(scf/send! app (resolve-form-session-id app ident)
   :event/save {})`. Falls back to `sc.session/ident->session-id`, which is the id `start-form!` uses, when no mapping
   is recorded."
  [app-or-instance form-ident]
  (let [state-map (raw.app/current-state app-or-instance)]
    (or (get-in state-map [::form-session-ids form-ident])
      (sc.session/ident->session-id form-ident))))

(def standard-action-buttons
  "The standard ::form/action-buttons button layout. Requires you include stardard-controls in your ::control/controls key."
  form-impl/standard-action-buttons)

(def standard-controls
  "The default value of ::control/controls for forms. Includes a :com.fulcrologic.rad.form/done, :com.fulcrologic.rad.form/undo, and :com.fulcrologic.rad.form/save button."
  {:com.fulcrologic.rad.form/done {:type   :button
                                   :local? true
                                   :label  (fn [this]
                                             (let [props           (comp/props this)
                                                   read-only-form? (?! (comp/component-options this :com.fulcrologic.rad.form/read-only?) this)
                                                   dirty?          (if read-only-form? false (or (:ui/new? props) (fs/dirty? props)))]
                                               (if dirty? (tr "Cancel") (tr "Done"))))
                                   :class  (fn [this]
                                             (let [props  (comp/props this)
                                                   dirty? (or (:ui/new? props) (fs/dirty? props))]
                                               (if dirty? "ui tiny primary button negative" "ui tiny primary button positive")))
                                   :action (fn [this] (cancel! {:com.fulcrologic.rad.form/master-form this}))}
   :com.fulcrologic.rad.form/undo {:type      :button
                                   :local?    true
                                   :disabled? (fn [this]
                                                (let [props           (comp/props this)
                                                      read-only-form? (?! (comp/component-options this :com.fulcrologic.rad.form/read-only?) this)
                                                      dirty?          (if read-only-form? false (or (:ui/new? props) (fs/dirty? props)))]
                                                  (not dirty?)))
                                   :label     (fn [_] (tr "Undo"))
                                   :action    (fn [this] (undo-all! {:com.fulcrologic.rad.form/master-form this}))}
   :com.fulcrologic.rad.form/save {:type      :button
                                   :local?    true
                                   :disabled? (fn [this]
                                                (let [props           (comp/props this)
                                                      read-only-form? (?! (comp/component-options this :com.fulcrologic.rad.form/read-only?) this)
                                                      remote-busy?    (seq (:com.fulcrologic.fulcro.application/active-remotes props))
                                                      dirty?          (if read-only-form? false (or (:ui/new? props) (fs/dirty? props)))]
                                                  (or (not dirty?) remote-busy?)))
                                   :label     (fn [_] (tr "Save"))
                                   :class     (fn [this]
                                                (let [props        (comp/props this)
                                                      remote-busy? (seq (:com.fulcrologic.fulcro.application/active-remotes props))]
                                                  (when remote-busy? "ui tiny primary button loading")))
                                   :action    (fn [this] (save! {:com.fulcrologic.rad.form/master-form this}))}})

(>def :com.fulcrologic.rad.form/form-env map?)

(def master-form
  "[component]

   Return the master form for the given component instance."
  form-impl/master-form)

(def master-form?
  "[this]
   [rendering-env form-instance]

   Returns true if the given react element `form-instance` is the master form in the supplied rendering env. You can
   also supply `this` if you have not already created a form rendering env, but that will be less efficient if you
   need the rendering env in other places."
  form-impl/master-form?)

(def form-key->attribute
  "[class-or-instance attribute-key]

   Get the RAD attribute definition for the given attribute key, given a class-or-instance that has that attribute
   as a field. Returns a RAD attribute, or nil if that attribute isn't a form field on the form."
  form-impl/form-key->attribute)

;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;
;; RENDERING
;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;

(defmulti render-element
  "Render a form structural element (e.g. :form-container, :form-body-container, :ref-container).
   Dispatches on [element style]."
  (fn [{:com.fulcrologic.rad.form/keys [form-instance] :as _renv} element]
    (let [copts        (comp/component-options form-instance)
          id-attr      (fo/id copts)
          layout-style (or
                         (get-in copts [:com.fulcrologic.rad.form/layout-styles element])
                         (?! (fro/style copts) id-attr _renv)
                         :default)]
      [element layout-style]))
  :hierarchy #?(:cljs fr/render-hierarchy
                :clj  (var fr/render-hierarchy)))

(defmethod render-element :default [_renv element]
  (log/error "No renderer was installed for form element" element)
  nil)

(def subform-options
  "[form-options]
   [form-options ref-attr-or-keyword]

   Find the subform options for the given form instance's ref-attr-or-keyword. Form-specific subform options
   takes precedence over any defined as fo/subform on the ref-attr-or-keyword. Runs the supported nested lambdas
   when found.

   If you supply ref-attr-or-keyword, then the result is a map of that refs subform-options.

   If you do NOT supply ref-attr-or-keyword, then the result is a map from ref-attr-key to subform-options IF that ref has
   subform options on the form or attribute.
   "
  fo/subform-options)

(def subform-ui
  "[form-options ref-key-or-attribute]

   Returns the UI component class for a subform of the given ref attribute."
  form-impl/subform-ui)

(def get-field-options
  "[form-options]
   [form-options attr-or-key]

   Get the fo/field-options for a form (arity 1) or a particular field (arity 2). Runs lambdas if necessary."
  form-impl/get-field-options)

(defn ref-container-renderer
  "Given the current rendering environment and an attribute: Returns the renderer that wraps and lays out
   elements of refs. This function interprets the ::form/subforms settings for referenced objects that
   will render as sub-forms, and looks for ::form/layout-style first in the subform settings, and next on the
   component options of the ::form/ui class itself:

   ```
   fo/subforms {ref-field-key {fo/layout-style some-style ; optional, choose/override style
                               fo/subform MyForm}
   ```
   "
  [{:com.fulcrologic.rad.form/keys [form-instance] :as _form-env} {:com.fulcrologic.rad.form/keys [field-style]
                                                                   ::attr/keys                    [qualified-key] :as attr}]
  (let [{:com.fulcrologic.rad.form/keys [field-styles] :as form-options} (comp/component-options form-instance)
        field-style (or (get field-styles qualified-key) field-style)]
    (if field-style
      (fn [env attr _] (render-field env attr))
      (fn [env _attr _]
        (render-element env :ref-container)))))

(defn attr->renderer
  "Given a form rendering environment and an attribute: returns the renderer that can render the given attribute.

  NOTE: With multimethod-based rendering, this now delegates to `render-field`. Retained for backward
  compatibility with code that needs to obtain a render function for an attribute."
  [env attr]
  (fn [renv a] (render-field renv a)))

;; NOTE: Do NOT register `:default` methods on upstream rendering multimethods (`fr/render-form`, `fr/render-field`,
;; ...) here. Upstream `com.fulcrologic.rad.form` registers its own (map-registry) `:default`s, it is loaded on every
;; full-stack JVM, and the last namespace loaded would win. This namespace's rendering entry points instead look for a
;; specific method (`specific-render-method`) and otherwise use the defaults below. See the ns docstring.

(defn specific-render-method
  "Returns the method that `multifn` would dispatch `args` to, or nil when that is the multimethod's `:default` method
   (or it has no method at all).

   This library renders through a plugin's specific `fr/*` methods, but never through a `:default` method of an
   upstream multimethod: which `:default` is installed depends on namespace load order (upstream
   `com.fulcrologic.rad.form` defines its own). When this returns nil, the caller uses its own default instead."
  [multifn & args]
  (let [dispatch-fn #?(:clj (.-dispatchFn ^clojure.lang.MultiFn multifn)
                       :cljs (-dispatch-fn multifn))
        method      (get-method multifn (apply dispatch-fn args))]
    (when-not (identical? method (get-method multifn :default))
      method)))

(defn default-render-field
  "The field renderer used when no plugin registered an `fr/render-field` method for the attribute's `[type style]`.
   Logs an error and renders nothing."
  [_env attr]
  (log/error "No renderer installed to support attribute" attr)
  nil)

(defn render-field
  "Given a form rendering environment and an attribute: renders that attribute as a form field (e.g. a label and an
   input) according to its type/style/value.

   Dispatches like `fr/render-field` (on `[type style]`) to the method a plugin registered, and uses
   `default-render-field` when there is none. It never calls `fr/render-field`'s `:default` method (see
   `specific-render-method`)."
  [env attr]
  (if-let [render (specific-render-method fr/render-field env attr)]
    (render env attr)
    (default-render-field env attr)))

(defn render-input
  "Renders an attribute as a form input according to its type/style/value. This is just like `render-field` but
   hints to the rendering layer that the label should NOT be rendered."
  [env attr]
  (render-field env (assoc attr fo/omit-label? true)))

(def rendering-env
  "[form-instance]
   [form-instance props]

   Create a form rendering environment. `form-instance` is the react element instance of the form (typically a master form),
   but this function can be called using an active sub-form. `props` should be the props of the `form-instance`, and are
   allowed to be passed as an optimization when you've already got them.

   NOTE: This function will automatically extract the master form from the computed props of form-instance in cases
   where you are in the context of a sub-form."
  form-impl/rendering-env)

(defn render-form-fields
  "Render JUST the form fields (and subforms). This will skip rendering the header/controls on the top-level form, and
   will skip the form container on subforms.

   If you use this on the top-level form then you will need to provide your own rendering of the controls for
   navigation, save, undo, etc.  You can use the support functions in this
   namespace (e.g. `save!`, `undo-all!`, `cancel!`) to implement the behavior of those controls.

   This function bypasses the body container for the form elements, so you may need to do additional work to wrap
   them for appropriate rendering (e.g. in the semantic-ui plugin, you'll need a div with the `form` class on it).
   "
  [form-instance props]
  (when-not (comp/component? form-instance)
    (throw (ex-info "Invalid form instance." {:form-instance form-instance})))
  (let [env (rendering-env form-instance props)]
    (render-element env :form-body-container)))

(defn default-render-layout [form-instance props]
  (when-not (comp/component? form-instance)
    (throw (ex-info "Invalid form instance propagated to render layout." {:form-instance form-instance})))
  (let [env (rendering-env form-instance props)]
    (render-element env :form-container)))

(defn render-layout
  "Render the complete layout of a form. This is the default body of normal form classes. It will call a render factory
   on any subforms, and they, in turn, will use this to render *their* body. Thus, any form can have a manually-overriden
   render body.

   Renders through the `fr/render-form` method a plugin registered for the form's `[id-key style]` dispatch value
   when there is one. Otherwise it renders `(render-element env :form-container)`, which is what plugins register for
   the standard layout. It never calls `fr/render-form`'s `:default` method (see `specific-render-method`)."
  [form-instance props]
  (when-not (comp/component? form-instance)
    (throw (ex-info "Invalid form instance propagated to render layout." {:form-instance form-instance})))
  (let [env     (rendering-env form-instance props)
        id-attr (comp/component-options form-instance fo/id)]
    (if-let [render (specific-render-method fr/render-form env id-attr)]
      (render env id-attr)
      (render-element env :form-container))))

;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;
;; Form creation/logic
;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;

(def find-fields
  "[form-class pred]

   Recursively walks the definition of a RAD form (form and all subforms), and returns the attribute qualified keys
   that match `(pred attribute)`"
  form-impl/find-fields)

(def optional-fields
  "[form-class]

   Returns all of the form fields from a form (recursively) that are not marked ao/required?"
  form-impl/optional-fields)

#?(:clj
   (defn validate-form-options!
     "Compile-time validation of `defsc-form` options. Throws `ex-info` if any
      UISM-engine-specific option keys are detected in an options map intended
      for the statechart engine."
     [options-map]
     (let [wrong-keys {:com.fulcrologic.rad.form/triggers
                       "Use sfo/triggers instead of fo/triggers. The statecharts engine uses a different callback signature: (fn [env data form-ident k old new] ops-vec)"
                       :com.fulcrologic.rad.form/machine
                       "Use sfo/statechart instead of fo/machine. The fo/machine option is for the UISM engine."
                       :will-enter
                       "Remove :will-enter. Statecharts routing handles form lifecycle automatically via sfro/statechart."
                       :will-leave
                       "Remove :will-leave. Use sfro/busy? for route-change guarding."
                       :route-denied
                       "Remove :route-denied. The routing statechart handles route denial automatically."}]
       (doseq [[k msg] wrong-keys]
         (when (contains? options-map k)
           (throw (ex-info (str "defsc-form compile error: " msg)
                    {:key k :form-options (keys options-map)})))))))

#?(:clj
   (s/def :com.fulcrologic.rad.form/defsc-form-args (s/cat
                                                      :sym symbol?
                                                      :doc (s/? string?)
                                                      :arglist (s/and vector? #(<= 2 (count %) 5))
                                                      :options map?
                                                      :body (s/* any?))))

#?(:clj
   (s/def :com.fulcrologic.rad.form/defsc-form-options (s/keys :req [::attr/attributes])))

(defn- sc [registry-key options]
  (let [cls (fn [])]
    (comp/configure-component! cls registry-key options)))

;; NOTE: This MUST be used within a lambda in the component, not as a static bit of query at compile time.
(defn form-options->form-query
  "Converts form options to the necessary EQL query for a form class."
  [{id-attr                        :com.fulcrologic.rad.form/id
    :com.fulcrologic.rad.form/keys [attributes]                 :as form-options}]
  (let [id-key             (::attr/qualified-key id-attr)
        {refs true scalars false} (group-by #(= :ref (::attr/type %)) attributes)
        query-with-scalars (into
                             [id-key
                              :ui/confirmation-message
                              :ui/route-denied?
                              :com.fulcrologic.rad.form/errors
                              [::po/options-cache '_]
                              [:com.fulcrologic.fulcro.application/active-remotes '_]
                              fs/form-config-join]
                             (map ::attr/qualified-key)
                             ;; Make sure id isn't included twice, if it is also to be displayed in the for
                             (remove #{id-attr} scalars))
        full-query         (into query-with-scalars
                             (mapcat (fn [{::attr/keys [qualified-key] :as attr}]
                                       (if-let [subform (subform-ui form-options attr)]
                                         [{qualified-key (comp/get-query subform)}]
                                         (let [k->attr        (into {} (map (fn [{::attr/keys [qualified-key] :as attr}] [qualified-key attr])) attributes)
                                               target-id-key  (::attr/target (k->attr qualified-key))
                                               fake-component (sc qualified-key {:query (fn [_] [target-id-key])
                                                                                 :ident (fn [_ props] [target-id-key (get props target-id-key)])})]
                                           (when-not target-id-key
                                             (log/warn "Reference attribute" qualified-key "in form has no subform ::form/ui, and no ::attr/target."))
                                           [{qualified-key (comp/get-query fake-component)}]))))
                             refs)]
    full-query))

(defn start-form!
  "Forms use a statechart to control their behavior. Normally that statechart is started when you route to
  it using the statecharts routing system. If you start with a form on-screen, or do not use routing, then you will
  have to call this function when the form first appears in order to ensure it operates. Calling this function is
  *destructive* and will re-start the form's statechart and destroy any current state in that form.

  * app - The app
  * id - The ID of the form, in the correct type (i.e. int, UUID, etc.). Use a `tempid` to create something new, otherwise
  the form will attempt to load the current value from the server.
  * form-class - The component class that will render the form and has the form's configuration.
  * params - Extra parameters to include in the initial data. The statechart definition you're using will
    determine the meanings of these (if any). The default chart supports:
    ** `:on-saved fulcro-txn` A transaction to run when the form is successfully saved. Exactly what you'd pass to `transact!`.
    ** `:on-cancel fulcro-txn` A transaction to run when the edit is cancelled.
    ** `:on-save-failed fulcro-txn` A transaction to run when the server refuses to save the data.
    ** `:embedded? boolean` Disable history and routing for embedded forms. Default false.

  The statechart definition used by this method can be overridden by setting `::form/statechart` in component options
  to a different statechart definition. Charts do *not* run in subforms, only in the master, which
  is what `form-class` will become for that chart.
  "
  ([app id form-class] (start-form! app id form-class {}))
  ([app id form-class params]
   (let [{::attr/keys [qualified-key]} (comp/component-options form-class :com.fulcrologic.rad.form/id)
         user-chart  (comp/component-options form-class sfro/statechart)
         machine-key (or (comp/component-options form-class sfro/statechart-id)
                       (when (keyword? user-chart) user-chart)
                       :com.fulcrologic.rad.form/form-chart)
         new?        (tempid/tempid? id)
         form-ident  [qualified-key id]
         session-id  (sc.session/ident->session-id form-ident)
         chart       (if (map? user-chart) user-chart form-chart)]
     ;; Register the chart
     (scf/register-statechart! app machine-key chart)
     (scf/start! app {:machine    machine-key
                      :session-id session-id
                      :data       {:fulcro/actors                    {:actor/form (scf/actor form-class form-ident)}
                                   :fulcro/aliases                   {:confirmation-message [:actor/form :ui/confirmation-message]
                                                                      :route-denied?        [:actor/form :ui/route-denied?]
                                                                      :server-errors        [:actor/form :com.fulcrologic.rad.form/errors]}
                                   :com.fulcrologic.rad.form/create? new?
                                   :options                          params}}))))

(defn abandon-form!
  "Stop the statechart for the given form without warning. Does not reset the form or give any warnings: just exits the statechart.
   You should only use this when you are embedding the form in something, and you are controlling the form directly. Usually,
   you will combine this with `undo-all!` and some kind of UI routing change."
  [app-ish form-ident]
  (let [session-id (resolve-form-session-id app-ish form-ident)]
    (scf/send! app-ish session-id :event/exit {})))

(defn form-busy?
  "Returns true if the form has unsaved changes. Used by the routing system
   (via `sfro/busy?`) to guard against navigating away from dirty forms.

   Called with pre-resolved props: `(form-busy? app props)` where props
   are the UI props of the form component, resolved by the routing system."
  [_app props]
  (boolean (and props (fs/dirty? props))))

(def form-pre-merge
  "[component-options key->attribute]

   Generate a pre-merge for a component that has the given for attribute map. Returns a proper
  pre-merge fn, or `nil` if none is needed"
  form-impl/form-pre-merge)

(def form-and-subform-attributes
  "[cls]

   Find all attributes that are referenced by a form and all of its subforms, recursively."
  form-impl/form-and-subform-attributes)

(defn default-validator
  "Returns the validator a form gets when it has no `fo/validator`. It is equivalent to upstream RAD's
   `(attr/make-attribute-validator (form-and-subform-attributes Form) true)`: every attribute of the form and of all its
   subforms (refs included) is checked with `attr/valid-value?`, which honors `ao/required?` (blank strings fail) and
   `ao/valid?`.

   `get-class` is a `(fn [] form-class)`. `convert-options` runs before the class exists, so the validator resolves the
   class when it is first called and caches what it builds for that class (a different class at the same registry
   key, e.g. after a hot reload, rebuilds it). Like any `fs/make-validator` result it has a `[form]` arity (whole form,
   recursively) and a `[form field]` arity."
  [get-class]
  (let [cache         (atom nil)
        validator-for (fn []
                        (let [cls (get-class)
                              {cached-class :class cached :validator} @cache]
                          (if (and cls (identical? cls cached-class))
                            cached
                            (let [v (attr/make-attribute-validator (form-and-subform-attributes cls) true)]
                              (when cls
                                (reset! cache {:class cls :validator v}))
                              v))))]
    (fn default-form-validator
      ([form] ((validator-for) form))
      ([form field] ((validator-for) form field)))))

(defn convert-options
  "Runtime conversion of form options to what comp/configure-component! needs. `registry-key` is the form's registry
   key (or, from `form`, a `(fn [] form-class)`)."
  [registry-key location options]
  (required! location options :com.fulcrologic.rad.form/attributes vector?)
  (required! location options :com.fulcrologic.rad.form/id attr/attribute?)
  (let [{:com.fulcrologic.rad.form/keys [id attributes query-inclusion]} options
        get-class                  (cond
                                     (keyword? registry-key) #(rc/registry-key->class registry-key)
                                     (fn? registry-key) registry-key
                                     :else #(some-> location :registry-key rc/registry-key->class))
        will-enter                 (:will-enter options)
        user-statechart            (sfo/statechart options)
        id-key                     (::attr/qualified-key id)
        form-field?                (fn [{::attr/keys [identity? computed-value]}] (and
                                                                                    (not computed-value)
                                                                                    (not identity?)))
        attribute-map              (attr/attribute-map attributes)
        pre-merge                  (form-pre-merge options attribute-map)
        base-options               (merge
                                     {:com.fulcrologic.rad.form/validator   (default-validator get-class)
                                      :com.fulcrologic.rad.control/controls standard-controls}
                                     options
                                     (cond->
                                       {:ident                                   (fn [_ props] [id-key (get props id-key)])
                                        :com.fulcrologic.rad.form/key->attribute attribute-map
                                        :fulcro/registry-key                     registry-key
                                        :form-fields                             (into #{}
                                                                                   (comp
                                                                                     (filter form-field?)
                                                                                     (map ::attr/qualified-key))
                                                                                   attributes)
                                        sfro/busy?                               form-busy?
                                        sfro/initialize                          :always
                                        sfro/actors                              (let [rk (if (keyword? registry-key)
                                                                                            registry-key
                                                                                            (when (map? location) (:registry-key location)))]
                                                                                   (fn [_env data]
                                                                                     (let [ident (or (get-in data [:route/idents rk])
                                                                                                   (when-let [Target (rc/registry-key->class rk)]
                                                                                                     (when (rc/has-ident? Target)
                                                                                                       (rc/get-ident Target {}))))]
                                                                                       {:actor/form {:component rk :ident ident}})))}
                                       pre-merge (assoc :pre-merge pre-merge)
                                       (keyword? user-statechart) (assoc sfro/statechart-id user-statechart)
                                       (not (keyword? user-statechart)) (assoc sfro/statechart (or user-statechart form-chart))))
        attribute-query-inclusions (set (mapcat :com.fulcrologic.rad.form/query-inclusion attributes))
        inclusions                 (set/union attribute-query-inclusions (set query-inclusion))]
    (when (and #?(:cljs goog.DEBUG :clj true) will-enter)
      (warn-once! "WARNING: :will-enter in defsc-form" location "is ignored. Routing lifecycle is managed by statecharts routing."))
    (assoc base-options :query (fn [_] (cond-> (form-options->form-query base-options)
                                         (seq inclusions) (into inclusions))))))

#?(:clj
   (defn form-body [argslist body]
     (if (empty? body)
       `[(render-layout ~(first argslist) ~(second argslist))]
       body)))

#?(:clj
   (defn defsc-form*
     [env args]
     (binding [ms/*macro-error* (fn [e msg] #?(:bb (ms/default-macro-error e msg) :clj (ana/error e msg)))]
       (let [{:keys [sym doc arglist options body]} (s/conform :com.fulcrologic.rad.form/defsc-form-args args)
             options      (if (map? options)
                            (opts/macro-optimize-options env options #{:com.fulcrologic.rad.form/subforms :com.fulcrologic.rad.form/validation-messages :com.fulcrologic.rad.form/field-styles} {})
                            options)
             hooks?       (and (comp/cljs? env) (:use-hooks? options))
             nspc         (if (comp/cljs? env) (-> env :ns :name str) (name (ns-name *ns*)))
             fqkw         (keyword (str nspc) (name sym))
             body         (form-body arglist body)
             [thissym propsym computedsym extra-args] arglist
             location     (str nspc "." sym)
             render-form  (if hooks?
                            (#'comp/build-hooks-render sym thissym propsym computedsym extra-args body)
                            (#'comp/build-render sym thissym propsym computedsym extra-args body))
             options-expr `(assoc (convert-options ~fqkw ~location ~options) :render ~render-form
                             :componentName ~fqkw)]
         (when (some #(= '_ %) arglist)
           (throw (ms/macro-error env "The arguments of defsc-form must be unique symbols other than _.")))
         (cond
           hooks?
           `(do
              (declare ~sym)
              (let [options# ~options-expr]
                (defonce ~sym
                  (fn [js-props#]
                    (let [render# (:render (comp/component-options ~sym))
                          [this# props#] (comp/use-fulcro js-props# ~sym)]
                      (render# this# props#))))
                (comp/add-hook-options! ~sym options#)))

           (comp/cljs? env)
           `(do
              (declare ~sym)
              (let [options# ~options-expr]
                (defonce ~(vary-meta sym assoc :doc doc :jsdoc ["@constructor"])
                  (comp/react-constructor (:initLocalState options#)))
                (com.fulcrologic.fulcro.components/configure-component! ~sym ~fqkw options#)))

           :else
           `(do
              (declare ~sym)
              (let [options# ~options-expr]
                (def ~(vary-meta sym assoc :doc doc :once true)
                  (com.fulcrologic.fulcro.components/configure-component! ~(str sym) ~fqkw options#)))))))))

#?(:clj
   (defmacro defsc-form
     "Create a statechart-managed RAD form. The interactions are tunable by providing a custom statechart
      via the `sfo/statechart` option, and the rendering can either be generated (if you specify no body and
      have a UI plugin), or can be hand-coded as the body. See `render-layout` and `render-field`.

      This macro supports most of the same options as the normal `defsc` macro (you can use component lifecycle, hooks,
      etc.), BUT it generates the query/ident/initial state for you.

      Routing lifecycle is managed by the statecharts routing system via `sfro/statechart`, `sfro/busy?`,
      and `sfro/initialize`. The macro does NOT generate `:will-enter`, `:will-leave`, `:route-segment`,
      or `:allow-route-change?` — route segments are defined on `istate` in the routing chart.

      In general if you want to augment the form I/O then you should override `sfo/statechart` and integrate
      your logic into the statechart definition.
      "
     [& args]
     (let [{:keys [options]} (s/conform :com.fulcrologic.rad.form/defsc-form-args args)]
       (when (map? options)
         (validate-form-options! options)))
     (try
       (defsc-form* &env args)
       (catch Exception e
         (if (contains? (ex-data e) :tag)
           (throw e)
           (throw #?(:bb  (ms/macro-error &env "Unexpected internal error while processing defsc. Please check your syntax.")
                     :clj (ana/error &env "Unexpected internal error while processing defsc. Please check your syntax." e))))))))

;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;
;; LOGIC
;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;

(declare default-state)

(def default-to-many
  "[FormClass attribute]

   Use `default-state` on the top level form. This is part of the recursive implementation.

   Calculate a default value for any to-many attributes on the form. This is part of the recursive algorithm that
   can generate initial state for a new instance of a form.

   If a form has subform configuration that declares a `::form/default` which is a vector, then each element
   in that vector will generate new subform state.

   The result will be a `merge` of:

   ```
   (merge (form/default-state SubformClass id) default-value {id-key id})
   ```

   If no defaults are provided you will at least get something that will normalize properly.

   Example:

   ```
   (defattr people :people :ref
     {::attr/cardinality :many
      ::form/default-value [{}] ; used if form doesn't declare
      ...})

   (defsc Form [this props]
     {::form/id id
      ::form/columns [people]
      ::form/default-values {:people [{} {} {}]} ; overrides what is on attributes
      ::form/subforms {:people {::form/ui Person}}})
   ```

   Default value can be a 0-arg function. Each *value* can be a 1-arg function that receives a tempid to put on the
   new default entity.
   "
  form-impl/default-to-many)

(def default-to-one
  "[FormClass attribute]

   Use `default-state` on the top level form. This is part of the recursive implementation.

  Generates the default value for a to-one ref in a new instance of a form set. Has the same
  behavior as default-to-many, though the default values must be a map instead of a vector.

  Default value can be a no-arg function, but the argument list may change in future versions.

  The final result that will appear in the app state will be:

  ```
      (merge
        (default-state SubClass new-id)
        (when (map? default-value) default-value) ; local form's default value
        {id-key new-id})
  ```

  where `SubClass` is the UI class of the subform for the relation.
  "
  form-impl/default-to-one)

(def default-state
  "[FormClass new-id]

   Generate a potentially recursive tree of data that represents the tree of initial
  state for the given FormClass. Such generated trees will be rooted with the provided
  `new-id`, and will generate Fulcro tempids for all nested entities. To-one relations
  that have no default will not be included. To-many relations that have no default
  will default to an empty vector.

  The FormClass can have `::form/default-values`, a map from attribute *keyword* to the value
  to give that attribute in new instances of the form. A global default can be set on the
  attribute itself using `::form/default-value`.

  See the doc strings on default-to-one and default-to-many for more information on setting options.

  WARNING: If a rendering field style is given to a ref attribute on a field, then the default value will be
  the *raw* default value declared on the attribute or form, but should generally be nil."
  form-impl/default-state)

(def mark-fields-complete*
  "[state-map {:keys [entity-ident target-keys]}]

   Helper function against app state. This function marks `target-keys` as complete on the form given a set of
   keys that you consider initialized. Like form state's mark-complete, but on all of the target-keys that appear
   on the form or subforms recursively."
  form-impl/mark-fields-complete*)

(defn- all-keys [m]
  (reduce-kv
    (fn [result k v]
      (cond-> (conj result k)
        (map? v) (into (all-keys v))))
    #{}
    m))

(defn mark-all-complete! [master-form-instance]
  (let [session-id (resolve-form-session-id master-form-instance (comp/get-ident master-form-instance))]
    (scf/send! master-form-instance session-id :event/mark-complete)))

(def update-tree*
  "[state-map xform component-class component-ident]

   Run the given `(xform ui-props)` against the current ui props of `component-class`'s instance at `component-ident`
  in `state-map`. Returns an updated state map with the transformed ui-props re-normalized and merged back into app state."
  form-impl/update-tree*)

;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;
;; EXPRESSION HELPERS (from form_expressions.cljc)
;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;

(defn- actor-ident
  "Extract the ident for :actor/form from statechart data."
  [data]
  (get-in data [:fulcro/actors :actor/form :ident]))

(defn- actor-class
  "Resolve the component class for :actor/form from statechart data."
  [data]
  (scf/resolve-actor-class data :actor/form))

(defn- form-component-options
  "Get component options for the form actor's class."
  [data]
  (some-> (actor-class data) rc/component-options))

(defn- expr-subform-options
  "Get subform options for use in expression functions. Delegates to fo/subform-options."
  [form-options ref-key-or-attribute]
  (fo/subform-options form-options ref-key-or-attribute))

(defn- expr-subform-ui
  "Get the UI class for a subform, for use in expression functions."
  [form-options ref-key-or-attribute]
  (some-> (expr-subform-options form-options ref-key-or-attribute) fo/ui))

(defn created-form-route-update
  "Returns the routing update details needed after the first successful save of a new entity.
   The save merge remaps the form actor from a tempid ident to the persisted ident; we use the
   original startup ident to decide when the current route should be replaced instead of pushed."
  [data]
  (let [FormClass       (actor-class data)
        form-options    (some-> FormClass rc/component-options)
        form-ident      (actor-ident data)
        original-ident  (or (:original-ident data) form-ident)
        id-key          (some-> form-options fo/id ::attr/qualified-key)
        save-mutation   (or (get form-options fo/save-mutation) `form/save-form)
        mutation-result (scf/mutation-result data)
        persisted-id    (or (get-in mutation-result [save-mutation id-key])
                          (get mutation-result id-key)
                          (second form-ident))
        current-ident   [id-key persisted-id]
        route-target    (some-> FormClass rc/class->registry-key)]
    (when (and route-target
            id-key
            (not (get-in data [:options :embedded?]))
            (:com.fulcrologic.rad.form/create? data)
            (tempid/tempid? (second original-ident))
            (not= original-ident current-ident)
            (some? persisted-id)
            (not (tempid/tempid? persisted-id)))
      {:current-ident  current-ident
       :original-ident original-ident
       :route-target   route-target
       :session-id     (or (get-in (:fulcro/state-map data) [::form-session-ids original-ident])
                         (:_sessionid data))})))

(defn rewrite-created-form-route*
  "Pure state-map rewrite used after the first successful create save. Updates the active route
   to the persisted ID and migrates the form session lookup from the tempid ident to the real ident."
  [state-map route-target old-form-ident new-form-ident session-id]
  (let [routing-local-path (scf/local-data-path scr/session-id)
        session-id         (or (get-in state-map [::form-session-ids old-form-ident])
                             session-id)]
    (cond-> (-> state-map
              (assoc-in (conj routing-local-path :routing/parameters route-target :id)
                (second new-form-ident))
              (assoc-in (conj routing-local-path :route/idents route-target)
                new-form-ident))
      session-id
      (update ::form-session-ids
        (fn [session-ids]
          (-> (or session-ids {})
            (dissoc old-form-ident)
            (assoc new-form-ident session-id)))))))

;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;
;; EXPRESSION FUNCTIONS (from form_expressions.cljc)
;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;

(defn store-options
  "Stores startup options from the initial event data into the statechart session data.
   Also invokes the `:started` trigger if defined on the form.
   Registers the session ID mapping so public API functions can find this chart."
  [env data _event-name event-data]
  (let [FormClass   (actor-class data)
        form-ident  (actor-ident data)
        session-id  (:_sessionid data)
        {{:keys [started]} sfo/triggers} (some-> FormClass rc/component-options)
        base-ops    [(ops/assign :options (or (:options data) event-data {}))
                     (ops/assign :original-ident form-ident)
                     (fops/apply-action assoc-in [::form-session-ids form-ident] session-id)]
        trigger-ops (when (fn? started)
                      (started env data form-ident))]
    (into base-ops (when (seq trigger-ops) trigger-ops))))

(defn create?
  "Condition predicate: Returns true if this form session is for creating a new entity."
  [_env data & _]
  (boolean
    (or (:com.fulcrologic.rad.form/create? data)
      (tempid/tempid? (second (actor-ident data))))))

(defn start-create-expr
  "Expression for creating a new form entity. Generates default state,
   merges it into the Fulcro state map, and sets up form config."
  [_env data _event-name _event-data]
  (let [FormClass        (actor-class data)
        form-ident       (actor-ident data)
        options          (:options data)
        form-overrides   (:initial-state options)
        id               (second form-ident)
        initial-state    (merge (default-state FormClass id) form-overrides)
        entity-to-merge  (fs/add-form-config FormClass initial-state)
        initialized-keys (all-keys initial-state)
        optional-keys    (optional-fields FormClass)]
    [(fops/apply-action merge/merge-component FormClass entity-to-merge)
     (fops/apply-action mark-fields-complete* {:entity-ident form-ident
                                               :target-keys  (set/union initialized-keys optional-keys)})]))

(defn start-load-expr
  "Expression for loading an existing form entity from the server."
  [_env data _event-name _event-data]
  (let [FormClass  (actor-class data)
        form-ident (actor-ident data)]
    (log/debug "Issuing load of pre-existing form entity" form-ident)
    [(fops/load form-ident FormClass
       {::sc/ok-event    :event/loaded
        ::sc/error-event :event/failed})]))

(defn- build-autocreate-ops
  "Builds ops to auto-create to-one subform entities that are nil and marked with autocreate-on-load?.
   Returns a sequence of `fops/apply-action` ops, or nil."
  [FormClass form-ident state-map]
  (let [form-options    (rc/component-options FormClass)
        attributes      (get form-options fo/attributes)
        subforms        (expr-subform-options form-options nil)
        possible-keys   (when subforms (set (keys subforms)))
        form-value      (get-in state-map form-ident)
        attrs-to-create (when (and attributes possible-keys)
                          (into []
                            (filter (fn [{::attr/keys [qualified-key type cardinality]}]
                                      (and
                                        (true? (get-in subforms [qualified-key :com.fulcrologic.rad.form/autocreate-on-load?]))
                                        (nil? (get form-value qualified-key))
                                        (contains? possible-keys qualified-key)
                                        (= :ref type)
                                        (or (= :one cardinality) (nil? cardinality)))))
                            attributes))]
    (when (seq attrs-to-create)
      (mapcat (fn [{::attr/keys [qualified-key target]}]
                (let [ui-class   (fo/ui (get subforms qualified-key))
                      id         (tempid/tempid)
                      new-entity (default-state ui-class id)
                      new-ident  [target id]]
                  [(fops/apply-action assoc-in (conj form-ident qualified-key) new-ident)
                   (fops/apply-action assoc-in new-ident new-entity)]))
        attrs-to-create))))

(defn- build-ui-props-ops
  "Builds ops to initialize user-defined UI props on a loaded form entity."
  [FormClass form-ident]
  (let [initialize-ui-props (some-> FormClass rc/component-options (get fo/initialize-ui-props))]
    (when initialize-ui-props
      [(fops/apply-action
         (fn [state-map]
           (let [denorm-props    (fns/ui->props state-map FormClass form-ident)
                 predefined-keys (set (keys denorm-props))
                 ui-props        (?! initialize-ui-props FormClass denorm-props)
                 query           (rc/get-query FormClass state-map)
                 k->component    (into {}
                                   (keep (fn [{:keys [key component]}]
                                           (when component {key component})))
                                   (:children (eql/query->ast query)))
                 all-ks          (set (keys ui-props))
                 allowed-keys    (set/difference all-ks predefined-keys)]
             (reduce
               (fn [s k]
                 (let [raw-value       (get ui-props k)
                       c               (k->component k)
                       component-ident (when c (rc/get-ident c raw-value))
                       value-to-place  (if (and c (vector? component-ident) (some? (second component-ident)))
                                         component-ident
                                         raw-value)]
                   (cond-> (assoc-in s (conj form-ident k) value-to-place)
                     c (merge/merge-component c raw-value))))
               state-map
               allowed-keys))))])))

;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;
;; OPS HELPERS — reusable building blocks for custom charts and expressions
;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;

(defn clear-server-errors-ops
  "Returns ops to clear server errors on the form."
  []
  [(fops/assoc-alias :server-errors [])])

(defn undo-all-ops
  "Returns ops to revert the form to pristine state and clear errors.
   `form-ident` is the Fulcro ident of the form entity."
  [form-ident]
  [(fops/assoc-alias :server-errors [])
   (fops/apply-action fs/pristine->entity* form-ident)])

(defn mark-complete-ops
  "Returns ops to mark all form fields as complete for validation.
   `form-ident` is the Fulcro ident of the form entity."
  [form-ident]
  [(fops/apply-action fs/mark-complete* form-ident)])

(defn mark-pristine-ops
  "Returns ops to mark the current form state as pristine (after save).
   `form-ident` is the Fulcro ident of the form entity."
  [form-ident]
  [(fops/apply-action fs/entity->pristine* form-ident)])

(defn- derive-fields-ops
  "Build operations for applying derive-fields triggers."
  [data event-data]
  (let [{:keys [form-key form-ident]} event-data
        form-class        (some-> form-key rc/registry-key->class)
        master-form-class (actor-class data)
        master-form-ident (actor-ident data)
        {{master-derive :derive-fields} sfo/triggers} (some-> master-form-class rc/component-options)
        {{:keys [derive-fields]} sfo/triggers} (some-> form-class rc/component-options)]
    (cond-> []
      derive-fields
      (conj (fops/apply-action update-tree* derive-fields form-class form-ident))

      (and (not= master-form-class form-class) master-derive)
      (conj (fops/apply-action update-tree* master-derive master-form-class master-form-ident)))))

(defn on-loaded-expr
  "Expression that runs when form data has been loaded successfully.
   Clears errors, handles autocreate, sets up form config, marks complete,
   derives fields, and invokes the `:after-load` trigger if defined."
  [env data _event-name _event-data]
  (let [FormClass      (actor-class data)
        form-ident     (actor-ident data)
        form-key       (rc/class->registry-key FormClass)
        state-map      (:fulcro/state-map data)
        {{:keys [after-load]} sfo/triggers} (some-> FormClass rc/component-options)
        after-load-ops (when (fn? after-load)
                         (after-load env data form-ident))]
    (log/debug "Loaded. Marking the form complete.")
    (into
      (into (clear-server-errors-ops)
        [(fops/apply-action fs/add-form-config* FormClass form-ident {:destructive? true})])
      (concat
        (mark-complete-ops form-ident)
        (build-autocreate-ops FormClass form-ident state-map)
        (build-ui-props-ops FormClass form-ident)
        (derive-fields-ops data {:form-key form-key :form-ident form-ident})
        (or after-load-ops [])))))

(defn load-picker-options-expr
  "Side-effect expression that loads picker options for all ref fields that have
   field-options configured. Returns nil (pure side-effect)."
  [env data _event-name _event-data]
  (let [app        (:fulcro/app env)
        FormClass  (actor-class data)
        form-ident (actor-ident data)
        state-map  (:fulcro/state-map data)
        props      (get-in state-map form-ident)
        options    (rc/component-options FormClass)
        attributes (fo/attributes options)]
    (when (and app attributes)
      (doseq [attr attributes]
        (let [qk            (ao/qualified-key attr)
              field-options (fo/get-field-options options attr)]
          (when (and field-options (po/query-key (merge attr field-options)))
            (po/load-options! app FormClass props attr)))))
    nil))

(defn on-load-failed-expr
  "Expression that sets server errors when form load fails."
  [_env _data _event-name _event-data]
  [(fops/assoc-alias :server-errors [{:message "Load failed."}])])

(defn attribute-changed-expr
  "Expression for handling field value changes."
  [env data _event-name event-data]
  (let [{:keys       [old-value form-key value form-ident]
         ::attr/keys [cardinality type qualified-key]} event-data
        form-class    (some-> form-key rc/registry-key->class)
        form-options  (some-> form-class rc/component-options)
        {{:keys [on-change]} sfo/triggers} form-options
        many?         (= :many cardinality)
        ref?          (= :ref type)
        value         (cond
                        (and ref? many? (nil? value)) []
                        (and many? (nil? value)) #{}
                        (and ref? many?) (filterv #(not (nil? (second %))) value)
                        (and ref? (nil? (second value))) nil
                        :else value)
        path          (when (and form-ident qualified-key)
                        (conj form-ident qualified-key))
        base-ops      (into (clear-server-errors-ops)
                        [(fops/apply-action fs/mark-complete* form-ident qualified-key)])
        value-ops     (cond
                        (and path (nil? value))
                        [(fops/apply-action update-in form-ident dissoc qualified-key)]

                        (and path (some? value))
                        [(fops/apply-action assoc-in path value)]

                        :else [])
        on-change-ops (when on-change
                        (on-change env data form-ident qualified-key old-value value))
        derive-ops    (derive-fields-ops data event-data)]
    (when #?(:clj true :cljs goog.DEBUG)
      (when-not path
        (log/error "Unable to record attribute change. Path cannot be calculated."))
      (when (and ref? many? (not (every? eql/ident? value)))
        (log/error "Setting a ref-many attribute to incorrect type. Value should be a vector of idents:" qualified-key value))
      (when (and ref? (not many?) (some? value) (not (eql/ident? value)))
        (log/error "Setting a ref-one attribute to incorrect type. Value should an ident:" qualified-key value)))
    (into base-ops (concat value-ops (or on-change-ops []) derive-ops))))

(defn blur-expr
  "Expression for handling blur events. Calls the :on-blur trigger from sfo/triggers if defined.
   The on-blur trigger receives (fn [env data form-ident qualified-key value] -> ops-vec)."
  [env data _event-name event-data]
  (let [{::attr/keys [qualified-key]
         :keys       [form-ident form-key value]} event-data
        form-class   (some-> form-key rc/registry-key->class)
        form-options (some-> form-class rc/component-options)
        {{:keys [on-blur]} sfo/triggers} form-options
        on-blur-ops  (when on-blur
                       (on-blur env data form-ident qualified-key value))]
    (or on-blur-ops nil)))

(defn mark-all-complete-expr
  "Expression for marking all form fields as complete for validation."
  [_env data _event-name _event-data]
  (mark-complete-ops (actor-ident data)))

(defn form-valid?
  "Condition predicate: Returns true if the form passes validation."
  [_env data & _]
  (let [FormClass  (actor-class data)
        form-ident (actor-ident data)
        state-map  (:fulcro/state-map data)
        proposed   (fs/completed-form-props state-map FormClass form-ident)]
    (valid? FormClass proposed)))

(defn prepare-save-expr
  "Expression for initiating the save flow. Calculates the diff and triggers the remote save mutation."
  [_env data _event-name event-data]
  (let [FormClass         (actor-class data)
        form-ident        (actor-ident data)
        state-map         (:fulcro/state-map data)
        form-options      (rc/component-options FormClass)
        id                (get form-options fo/id)
        save-mutation-sym (get form-options fo/save-mutation)
        master-pk         (::attr/qualified-key id)
        props             (fns/ui->props state-map FormClass form-ident)
        delta             (fs/dirty-fields props true)
        save-mutation     (or save-mutation-sym `form/save-form)
        params            (merge event-data
                            {::form/delta     delta
                             ::form/master-pk master-pk
                             ::form/id        (second form-ident)})]
    (into (clear-server-errors-ops)
      [(fops/invoke-remote [(list save-mutation params)]
         {:returning   :actor/form
          :ok-event    :event/saved
          :error-event :event/save-failed})])))

(defn on-saved-expr
  "Expression that runs after a successful save. Rewrites the URL for create saves,
   invokes any saved triggers, marks the form as pristine, and executes on-saved
   transactions."
  [env data _event-name _event-data]
  (let [route-update (created-form-route-update data)
        form-ident   (or (:current-ident route-update) (actor-ident data))
        FormClass    (actor-class data)
        options      (:options data)
        {{:keys [saved]} sfo/triggers} (some-> FormClass rc/component-options)
        {:keys [on-saved]} options
        app          (:fulcro/app env)
        base-ops     (mark-pristine-ops form-ident)
        route-ops    (when route-update
                       (let [{:keys [route-target original-ident current-ident session-id]} route-update]
                         [(ops/assign :com.fulcrologic.rad.form/create? false)
                          (ops/assign :original-ident current-ident)
                          (ops/assign [:fulcro/actors :actor/form :ident] current-ident)
                          (fops/apply-action rewrite-created-form-route*
                            route-target
                            original-ident
                            current-ident
                            session-id)]))
        saved-ops    (when (fn? saved)
                       (saved env data form-ident))
        _            (when (and app (seq on-saved))
                       (let [[id-key id] form-ident
                             {:keys [children] :as ast} (eql/query->ast on-saved)
                             new-ast (assoc ast :children
                                       (mapv (fn [{:keys [type] :as node}]
                                               (if (= type :call)
                                                 (assoc-in node [:params id-key] id)
                                                 node))
                                         children))
                             txn     (eql/ast->query new-ast)]
                         (log/debug "Running on-saved tx:" txn)
                         (rc/transact! app txn)))]
    ;; Pristine last, so that changes made by the :saved trigger don't leave the form dirty.
    (into [] (concat route-ops saved-ops base-ops))))

(defn on-save-failed-expr
  "Expression that handles save failure. Stores the `::form/errors` from the save mutation's return value in the
   form's `:server-errors` alias (read them with `server-errors`), then runs the `:save-failed` trigger and the
   `:on-save-failed` transaction.

   `scf/mutation-result` is already the mutation's return value (the response body's value for the mutation
   symbol), so the errors are read from it directly."
  [env data _event-name _event-data]
  (let [FormClass    (actor-class data)
        form-ident   (actor-ident data)
        options      (:options data)
        comp-options (rc/component-options FormClass)
        {:keys [save-failed]} (get comp-options sfo/triggers)
        errors       (some-> (scf/mutation-result data) :com.fulcrologic.rad.form/errors)
        {:keys [on-save-failed]} options
        app          (:fulcro/app env)
        base-ops     (when (seq errors)
                       [(fops/assoc-alias :server-errors errors)])
        trigger-ops  (when (fn? save-failed)
                       (save-failed env data form-ident))
        _            (when (and app (seq on-save-failed))
                       (rc/transact! app on-save-failed))]
    (into (or base-ops []) (or trigger-ops []))))

(defn undo-all-expr
  "Expression for undoing all form changes. Clears errors and restores pristine state."
  [_env data _event-name _event-data]
  (undo-all-ops (actor-ident data)))

(defn prepare-leave-expr
  "Expression that prepares data for leaving a form. Stores the abandoned? flag."
  [_env _data _event-name _event-data]
  [(ops/assign :abandoned? true)])

(defn leave-form-expr
  "Expression that executes form cleanup when leaving."
  [env data _event-name _event-data]
  (let [FormClass    (actor-class data)
        form-ident   (actor-ident data)
        state-map    (:fulcro/state-map data)
        cancel-route (or (?! (some-> FormClass rc/component-options fo/cancel-route)
                           (:fulcro/app env)
                           (fns/ui->props state-map FormClass form-ident))
                       :back)

        {:keys [on-cancel embedded?]} (:options data)
        app          (:fulcro/app env)
        base-ops     [(fops/apply-action fs/pristine->entity* form-ident)]
        _            (when (and app (seq on-cancel))
                       (rc/transact! app on-cancel))
        _            (when (and app (not embedded?) cancel-route)
                       (cond
                         (map? cancel-route)
                         (let [{:keys [target params]} cancel-route]
                           (when-let [cls (rc/registry-key->class target)]
                             (scr/route-to! app cls params)))

                         (= :back cancel-route) (scr/route-back! app)
                         (= :none cancel-route) nil
                         (or (string? cancel-route)
                           (comp/component-class? cancel-route)
                           (symbol? cancel-route)
                           (keyword? cancel-route)) (when-let [cls (rc/registry-key->class cancel-route)]
                                                      (scr/route-to! app cls {}))))]
    base-ops))

(defn route-denied-expr
  "Expression for handling route-denied events."
  [env data _event-name event-data]
  (let [{:keys [form]} event-data
        Form         (some-> form rc/registry-key->class)
        user-confirm (some-> Form rc/component-options (get fo/confirm))]
    (if (= :async user-confirm)
      [(ops/assign :desired-route event-data)
       (fops/assoc-alias :route-denied? true)]
      (let [confirm-fn (or user-confirm #?(:cljs js/confirm :clj (constantly true)))]
        (if (confirm-fn "You will lose unsaved changes. Are you sure?")
          (leave-form-expr env data nil nil)
          nil)))))

(defn continue-abandoned-route-expr
  "Expression for continuing a previously denied route change."
  [env data _event-name _event-data]
  (let [form-ident (actor-ident data)
        app        (:fulcro/app env)]
    (when app
      (scr/force-continue-routing! app))
    [(fops/assoc-alias :route-denied? false)
     (fops/apply-action fs/pristine->entity* form-ident)]))

(defn clear-route-denied-expr
  "Expression for clearing the route-denied flag."
  [_env _data _event-name _event-data]
  [(fops/assoc-alias :route-denied? false)])

(defn add-row-expr
  "Expression for adding a child row to a subform relation."
  [env data _event-name event-data]
  (let [{:com.fulcrologic.rad.form/keys [order parent-relation parent child-class
                                         initial-state default-overrides]} event-data
        form-options      (some-> parent rc/component-options)
        {{:keys [on-change]} sfo/triggers} form-options
        parent-ident      (rc/get-ident parent)
        relation-attr     (form-key->attribute parent parent-relation)
        many?             (attr/to-many? relation-attr)
        target-path       (conj parent-ident parent-relation)
        state-map         (:fulcro/state-map data)
        old-value         (get-in state-map target-path)
        new-child         (if (map? initial-state)
                            initial-state
                            (merge
                              (default-state child-class (tempid/tempid))
                              default-overrides))
        child-ident       (rc/get-ident child-class new-child)
        optional-keys     (optional-fields child-class)
        merge-and-config  (fn [s]
                            (-> s
                              (merge/merge-component child-class new-child
                                (if many? (or order :append) :replace) target-path)
                              (fs/add-form-config* child-class child-ident)
                              ((fn [sm]
                                 (reduce
                                   (fn [s k] (fs/mark-complete* s child-ident k))
                                   sm
                                   (concat optional-keys (keys new-child)))))))
        base-ops          [(fops/apply-action merge-and-config)]
        derive-event-data {:form-key   (when parent (rc/class->registry-key (rc/component-type parent)))
                           :form-ident parent-ident}
        derive-ops        (derive-fields-ops data derive-event-data)]
    (when-not relation-attr
      (log/error "Cannot add child because you forgot to put the attribute for" parent-relation
        "in the fo/attributes of" (when parent (rc/component-name parent))))
    (into base-ops derive-ops)))

(defn delete-row-expr
  "Expression for deleting a child row from a subform relation."
  [env data _event-name event-data]
  (let [{:com.fulcrologic.rad.form/keys [form-instance child-ident parent parent-relation]} event-data
        form-options      (some-> parent rc/component-options)
        {{:keys [on-change]} sfo/triggers} form-options
        relation-attr     (form-key->attribute parent parent-relation)
        many?             (attr/to-many? relation-attr)
        child-ident       (or child-ident (when form-instance (rc/get-ident form-instance)))
        parent-ident      (rc/get-ident parent)
        target-path       (conj parent-ident parent-relation)
        delete-ops        (if many?
                            [(fops/apply-action fns/remove-ident child-ident target-path)]
                            [(fops/apply-action update-in parent-ident dissoc parent-relation)])
        derive-event-data {:form-key   (when parent (rc/class->registry-key (rc/component-type parent)))
                           :form-ident parent-ident}
        derive-ops        (derive-fields-ops data derive-event-data)]
    (into delete-ops derive-ops)))

;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;
;; CHART DEFINITION (from form_chart.cljc)
;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;

(def form-chart
  "The default statechart for RAD forms. Manages the full lifecycle of entity editing:
   loading, creating, editing, saving, undo, route guarding, subform management, and dirty tracking.

   This chart can be overridden per-form via the `sfo/statechart` component option."
  (statechart {:initial :initial}
    (data-model {:expr (fn [_ _ _ _] {:options {}})})

    (state {:id :initial}
      (on-entry {}
        (script {:expr store-options}))
      (transition {:cond create? :target :state/creating})
      (transition {:target :state/loading}))

    (state {:id :state/creating}
      (on-entry {}
        (script {:expr start-create-expr}))
      (transition {:target :state/editing}))

    (state {:id :state/active :initial :state/loading}
      (on :event/exit :state/exited)

      (state {:id :state/loading}
        (on-entry {}
          (script {:expr start-load-expr}))
        (on :event/loaded :state/editing
          (script {:expr on-loaded-expr}))
        (on :event/failed :state/load-failed
          (script {:expr on-load-failed-expr}))
        (on :event/reload :state/loading
          (script {:expr start-load-expr})))

      (state {:id :state/load-failed}
        (on :event/reload :state/loading))

      (state {:id :state/editing}
        (on-entry {}
          (script {:expr load-picker-options-expr}))
        (on :event/reload :state/loading
          (script {:expr start-load-expr}))
        (handle :event/mark-complete mark-all-complete-expr)
        (handle :event/attribute-changed attribute-changed-expr)
        (handle :event/blur blur-expr)
        (handle :event/add-row add-row-expr)
        (handle :event/delete-row delete-row-expr)
        (transition {:event :event/save :cond form-valid? :target :state/saving}
          (script {:expr prepare-save-expr}))
        (handle :event/save mark-all-complete-expr)
        (handle :event/reset undo-all-expr)
        (on :event/cancel :state/leaving
          (script {:expr prepare-leave-expr}))
        (handle :event/route-denied route-denied-expr)
        (handle :event/continue-abandoned-route continue-abandoned-route-expr)
        (handle :event/clear-route-denied clear-route-denied-expr))

      (state {:id :state/saving}
        (on :event/saved :state/editing
          (script {:expr on-saved-expr}))
        (on :event/save-failed :state/editing
          (script {:expr on-save-failed-expr})))

      (state {:id :state/leaving}
        (on-entry {}
          (script {:expr leave-form-expr}))
        (transition {:target :state/exited})))

    (final {:id :state/exited})))

;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;
;; CHART FRAGMENTS (from form_machines.cljc)
;; Reusable chart pieces for writing custom form statecharts
;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;

(def global-transitions
  "Reusable transitions for exit, reload, and mark-complete. Include these
   in any state that should support the standard global form events."
  [(on :event/exit :state/exited)
   (on :event/reload :state/loading
     (script {:expr start-load-expr}))
   (handle :event/mark-complete mark-all-complete-expr)])

(def editing-field-transitions
  "Reusable transitions for field editing events (attribute-changed, blur)."
  [(handle :event/attribute-changed attribute-changed-expr)
   (handle :event/blur blur-expr)])

(def editing-subform-transitions
  "Reusable transitions for subform management events (add-row, delete-row)."
  [(handle :event/add-row add-row-expr)
   (handle :event/delete-row delete-row-expr)])

(def editing-save-transitions
  "Reusable transitions for the save flow. Includes conditional save (validation)
   with fallback to marking all fields complete on invalid."
  [(transition {:event :event/save :cond form-valid? :target :state/saving}
     (script {:expr prepare-save-expr}))
   (handle :event/save mark-all-complete-expr)])

(def editing-cancel-transitions
  "Reusable transitions for cancel, undo, and route guarding."
  [(handle :event/reset undo-all-expr)
   (on :event/cancel :state/leaving
     (script {:expr prepare-leave-expr}))
   (handle :event/route-denied route-denied-expr)
   (handle :event/continue-abandoned-route continue-abandoned-route-expr)
   (handle :event/clear-route-denied clear-route-denied-expr)])

(def all-editing-transitions
  "All standard editing state transitions combined."
  (into []
    (concat global-transitions
      editing-field-transitions
      editing-subform-transitions
      editing-save-transitions
      editing-cancel-transitions)))

(defn save!
  "Trigger a save on the given form rendering env. `addl-save-params` is a map of data that can
   optionally be included in the form's save, which will be available to the server-side mutation
   (and therefore save middleware). Defaults to whatever the form's `fo/save-params` has."
  ([{this :com.fulcrologic.rad.form/master-form :as form-rendering-env}]
   (let [save-params (comp/component-options this :com.fulcrologic.rad.form/save-params)
         params      (or (?! save-params form-rendering-env) {})]
     (save! form-rendering-env params)))
  ([{this :com.fulcrologic.rad.form/master-form :as _form-rendering-env} addl-save-params]
   (let [session-id (resolve-form-session-id this (comp/get-ident this))]
     (scf/send! this session-id :event/save addl-save-params))))

(defn undo-all!
  "Trigger an undo of all changes on the given form rendering env."
  [{this :com.fulcrologic.rad.form/master-form}]
  (let [session-id (resolve-form-session-id this (comp/get-ident this))]
    (scf/send! this session-id :event/reset {})))

(defn cancel!
  "Trigger a cancel of all changes on the given form rendering env. This is like undo, but attempts to route away from
   the form."
  [{this :com.fulcrologic.rad.form/master-form}]
  (let [session-id (resolve-form-session-id this (comp/get-ident this))]
    (scf/send! this session-id :event/cancel {})))

(defn add-child!
  "Add a child.

  * form-instance - The form that has the relation to the children. E.g. `this` of a `Person`.
  * parent-relation - The keyword of the join to the children. E.g. `:person/addresses`
  * ChildForm - The form UI component that represents the child form.
  * options - Additional options. Currently only supports `::form/order`, which defaults to `:prepend`.

  If you pass just an `env`, then you must manually augment it with:

  ```
  (form/add-child! (assoc env
                     ::form/order :prepend
                     ::form/parent-relation :person/addresses
                     ::form/parent form-instance
                     ::form/child-class ui))
  ```

  See renderers for usage examples.

  If you use the variant `form-instance`, then the `options` are (the can be non-namespaced, or use ::form/...):

  :order - :prepend of :append (default)
  :initial-state - A map that will be used for the new child (YOU MUST add a tempid ID to this map. It will not use default-state at all)
  :default-overrides - A map that will be merged into the calculated `default-state` of the new child. (NOT USED if you
    supply `:initial-state`).

  The options can also include any keyword you want (namespaced preferred) and will appear in event-data of the state
  machine (useful if you customized the state machine). NOTE: The above three options will be renamed to include the :com.fulcrologic.rad.form/form
  namespace when passed through to the state machine.
  "
  ([{:com.fulcrologic.rad.form/keys [master-form] :as env}]
   (let [session-id (resolve-form-session-id master-form (comp/get-ident master-form))]
     (scf/send! master-form session-id :event/add-row env)))
  ([form-instance parent-relation ChildForm]
   (add-child! form-instance parent-relation ChildForm {}))
  ([form-instance parent-relation ChildForm {:keys [order initial-state default-overrides] :as options}]
   (let [env     (rendering-env form-instance)
         options (dissoc options :order :initial-state :default-overrides)]
     (add-child! (merge
                   env
                   {:com.fulcrologic.rad.form/order :prepend}
                   options
                   (cond-> {:com.fulcrologic.rad.form/parent-relation parent-relation
                            :com.fulcrologic.rad.form/parent          form-instance
                            :com.fulcrologic.rad.form/child-class     ChildForm}
                     order (assoc :com.fulcrologic.rad.form/order order)
                     initial-state (assoc :com.fulcrologic.rad.form/initial-state initial-state)
                     default-overrides (assoc :com.fulcrologic.rad.form/default-overrides default-overrides)))))))

(defn delete-child!
  "Delete the current form instance from the parent relation of its containing form. You may pass either a
   rendering env (if you've constructed one via `rendering-env` in the current form) or `this` OF THE
   ITEM THAT IS TO BE DELETED.

   If you want to use this FROM the parent, then you have to pass the parent-instance, parent-relation,
   and child ident to remove.

   NOTE: This removes the child from the form. You are responsible for augmenting save middleware to
   actually completely remove the child from the database since there is no way from the form or base
   model to know if removing a relationship to the child should also remove the child itself.

   See also `delete!` for deleting the top-level (entire) form/entity.
   "
  ([this-or-rendering-env]
   (let [{:com.fulcrologic.rad.form/keys [master-form] :as env} (if (comp/component-instance? this-or-rendering-env)
                                                                  (rendering-env this-or-rendering-env)
                                                                  this-or-rendering-env)
         session-id (resolve-form-session-id master-form (comp/get-ident master-form))]
     (scf/send! master-form session-id :event/delete-row env)))
  ([parent-instance relation-key child-ident]
   (let [env (assoc (rendering-env parent-instance)
               :com.fulcrologic.rad.form/parent parent-instance
               :com.fulcrologic.rad.form/parent-relation relation-key
               :com.fulcrologic.rad.form/child-ident child-ident)]
     (delete-child! env))))

(defn read-only?
  "Returns true if the given attribute is meant to show up as read only on the given form instance. Attributes
  configure this by placing a boolean value (or function returning boolean) on the attribute at `::attr/read-only?`.

  The form's options may also include `::form/read-only-fields` as a set (or a function returning a set) of the keys that should
  currently be considered read-only. If it is a function it will only be passed the form instance.

  If the form has a `::form/read-only?` option that is `true` (or a `(fn [form-instance] boolean?)` that returns true) then
  *everything* on the form will be read-only.

  If you use a function for read only detection it will be passed the `form-instance` and the `attribute` being
  checked. You may reach into app state to examine things, but beware that doing so may not dynamically update
  as you'd expect."
  [form-instance {::attr/keys [qualified-key identity? read-only? computed-value] :as attr}]
  [comp/component? ::attr/attribute => boolean?]
  (let [{:com.fulcrologic.rad.form/keys [read-only-fields]
         read-only-form?                :com.fulcrologic.rad.form/read-only?} (comp/component-options form-instance)
        master-form       (comp/get-computed form-instance :com.fulcrologic.rad.form/master-form)
        master-read-only? (some-> master-form (comp/component-options :com.fulcrologic.rad.form/read-only?))]
    (boolean
      (or
        (?! read-only-form? form-instance)
        (?! master-read-only? master-form)
        identity?
        (?! read-only? form-instance attr)
        computed-value
        (let [read-only-fields (?! read-only-fields form-instance)]
          (and (set? read-only-fields) (contains? read-only-fields qualified-key)))))))

(def field-visible? "See `form.impl/field-visible?`" form-impl/field-visible?)
(def omit-label? "See `form.impl/omit-label?`" form-impl/omit-label?)

(def legacy-delete-entity-symbol
  "The mutation symbol deletes travel under on the wire: `com.fulcrologic.rad.form/delete-entity`, which upstream
   `com.fulcrologic.rad.form/resolvers` registers on servers."
  'com.fulcrologic.rad.form/delete-entity)

(def pathom2-server-delete-entity-mutation
  "Pathom 2 server mutation (a `::pc/sym`/`::pc/mutate` map) for `legacy-delete-entity-symbol`. It runs the
   `::form/delete-middleware` that the form pathom plugin puts in the env. Servers normally get the same mutation from
   upstream `com.fulcrologic.rad.form/resolvers`; register only one of the two."
  {:com.wsscode.pathom.connect/sym    legacy-delete-entity-symbol
   :com.wsscode.pathom.connect/mutate (fn [env params]
                                        (if-let [delete-middleware (:com.fulcrologic.rad.form/delete-middleware env)]
                                          (let [delete-env (assoc env :com.fulcrologic.rad.form/params params)]
                                            (delete-middleware delete-env))
                                          (throw (ex-info "form/pathom-plugin in not installed on Pathom parser." {}))))})

(m/defmutation delete-entity
  "Client mutation behind `delete!`. `params` is `{id-key id}`. Sends `legacy-delete-entity-symbol` to the remote and,
   once the server confirms, removes the entity (and every ident pointing at it) from app state.

   It dispatches locally under this namespace's symbol, so it neither depends on nor conflicts with upstream's CLJS
   `com.fulcrologic.rad.form/delete-entity` client mutation, whether or not upstream's form ns is loaded."
  [params]
  (ok-action [{:keys [state]}]
    (let [[id-key id] (first params)]
      (swap! state fns/remove-entity [id-key id])))
  (remote [env]
    (m/with-server-side-mutation env legacy-delete-entity-symbol)))

(defn delete!
  "Delete the given entity from local app state and the remote (if present). This method assumes that the
   given entity is *not* currently being edited and can be used from anyplace else in the application.

   Works in CLJ and CLJS. The remote receives `com.fulcrologic.rad.form/delete-entity` with `{id-key entity-id}`; the
   entity leaves app state when the server confirms (see `delete-entity`)."
  [this id-key entity-id]
  (comp/transact! this [(delete-entity {id-key entity-id})]))

(defn input-blur!
  "Helper: Informs the form's statechart that focus has left an input. Requires a form rendering env, attr keyword,
   and the current value."
  [{:com.fulcrologic.rad.form/keys [form-instance master-form]} k value]
  (let [form-ident (comp/get-ident form-instance)
        session-id (resolve-form-session-id master-form (comp/get-ident master-form))]
    (scf/send! master-form session-id :event/blur
      {::attr/qualified-key k
       :form-ident          form-ident
       :form-key            (comp/class->registry-key (comp/react-type form-instance))
       :value               value})))

(defn input-changed!
  "Helper: Informs the form's statechart that an input's value has changed. Requires a form rendering env, attr keyword,
   and the current value.

   Using a value of `nil` will cause the field to become empty in an attribute-aware way:

   - If the cardinality is to-one, will be dissoc'd
   - Scalar to-many will be set to #{} instead.
   - Ref to-many will be set to [] instead.

   Furthermore, idents that contain a nil ID are considered nil."
  [{:com.fulcrologic.rad.form/keys [form-instance master-form] :as _env} k value]
  (let [form-ident (comp/get-ident form-instance)
        old-value  (get (comp/props form-instance) k)
        session-id (resolve-form-session-id master-form (comp/get-ident master-form))]
    (scf/send! form-instance session-id :event/attribute-changed
      {::attr/qualified-key k
       :form-ident          form-ident
       :form-key            (comp/class->registry-key (comp/react-type form-instance))
       :old-value           old-value
       :value               value})))

(def computed-value
  "[env attr]

   Returns the computed value of the given attribute on the form from `env` (if it is a computed attribute).

  Computed attributes are regular attributes with no storage (though they may have resolvers) and a `::attr/computed-value`
  function. Such a function will be called with the form rendering env and the attribute definition itself."
  form-impl/computed-value)

(def field-label
  "[form-env attribute]

   Returns a human readable label for a given attribute (which can be declared on the attribute, and overridden on the
  specific form). Defaults to the capitalized name of the attribute qualified key. Labels can be configured
  on the form that renders them or on the attribute. The form overrides the attribute.

  * On an attribute `::form/field-label`: A string or function returning a string.
  * On a form `::form/field-labels`: A map from attribute keyword to a string or function returning a string.

  The ao/label option can be used to provide a default that applies in all contexts.

  If label functions are used they are passed the form instance that is rendering them. They must not side-effect.
  "
  form-impl/field-label)

(defn- validity
  "Calls a form `validator` (`fo/validator`) with `args` (`form-props`, optionally followed by a field key) the way
   CLJS calls any function: through `lambda/->arity-tolerant`, so extra args are dropped, and with nil for args the
   validator requires but was not given. So both a `(fn [props])` and a `(fn [form field])` validator can be called
   with one or two args without an arity error. Returns what the validator returns (`:valid`, `:invalid` or
   `:unchecked`)."
  [validator & args]
  #?(:clj
     (let [{:keys [variadic? arities]} (lambda/fn-arities validator)
           arg-count (count args)]
       (if (or variadic? (empty? arities) (some #(<= % arg-count) arities))
         (apply (lambda/->arity-tolerant validator) args)
         (apply validator (take (apply min arities) (concat args (repeat nil))))))
     :cljs
     (apply (lambda/->arity-tolerant validator) args)))

(defn invalid?
  "Returns true if the validator on the form in `env` indicates that some form field(s) are invalid. Note that a
  field does not report valid OR invalid until it is marked complete (usually on blur)."
  ([form-rendering-env]
   (let [{:com.fulcrologic.rad.form/keys [form-instance]} form-rendering-env
         props (comp/props form-instance)]
     (invalid? form-instance props)))
  ([form-class-or-instance props]
   (let [{:com.fulcrologic.rad.form/keys [validator]} (comp/component-options form-class-or-instance)]
     (boolean (and validator (= :invalid (validity validator props)))))))

(defn valid?
  "Returns true if the validator on the form in `env` indicates that all of the form fields are valid. Note that a
  field does not report valid OR invalid until it is marked complete (usually on blur)."
  ([form-rendering-env]
   (let [{:com.fulcrologic.rad.form/keys [form-instance]} form-rendering-env
         props (comp/props form-instance)]
     (valid? form-instance props)))
  ([form-class-or-instance props]
   (let [{:com.fulcrologic.rad.form/keys [attributes validator]} (comp/component-options form-class-or-instance)
         required-attributes   (filter ::attr/required? attributes)
         all-required-present? (or
                                 (empty? required-attributes)
                                 (every?
                                   (fn [attr]
                                     (let [k   (ao/qualified-key attr)
                                           v   (get props k)
                                           ok? (if (= :ref (ao/type attr))
                                                 (not (empty? v))
                                                 (some? v))]
                                       #?(:cljs
                                          (when (and goog.DEBUG (not ok?))
                                            (log/debug "Form is not valid because required attribute is missing:" k)))
                                       ok?))
                                   required-attributes))]
     (and
       all-required-present?
       (or
         (not validator)
         (= :valid (validity validator props)))))))

(def field-style-config "See `form.impl/field-style-config`" form-impl/field-style-config)
(def field-autocomplete "See `form.impl/field-autocomplete`" form-impl/field-autocomplete)

(def wrap-env
  "[save-middleware delete-middleware]
   [base-wrapper save-middleware delete-middleware]

   Build a (fn [env] env') that adds RAD form-related data to an env. If `base-wrapper` is supplied, then it will be called
   as part of the evaluation, allowing you to build up a chain of environment middleware.

   ```
   (def build-env
     (-> (wrap-env save-middleware delete-middleware)
        ...))

   ;; Pathom 2
   (def env-plugin (p/env-wrap-plugin build-env))

   ;; Pathom 3
   (let [base-env (pci/register [...])
         env (build-env base-env)]
      (process env eql))
   ```

   similar to Ring middleware.
   "
  form-impl/wrap-env)

(defn invalid-attribute-value?
  "Returns true if the given `attribute` is invalid in the given form `env` context. This is meant to be used in UI
  functions, not resolvers/mutations. If there is a validator defined on the master form it completely overrides all
  attribute validators. Every `defsc-form` has one: its `fo/validator`, or the `default-validator` built from the
  attributes of the form and its subforms, so this agrees with the save guard."
  [{:com.fulcrologic.rad.form/keys [form-instance master-form] :as _env} attribute]
  (let [k              (::attr/qualified-key attribute)
        props          (comp/props form-instance)
        value          (and attribute (get props k))
        checked?       (fs/checked? props k)
        required?      (get attribute ao/required? false)
        form-validator (comp/component-options master-form :com.fulcrologic.rad.form/validator)
        invalid?       (or
                         (and checked? required? (or (nil? value) (and (string? value) (empty? value))))
                         (and checked? (not form-validator) (not (attr/valid-value? attribute value props k)))
                         (and form-validator (= :invalid (validity form-validator props k))))]
    invalid?))

(def validation-error-message
  "[form-env attribute]

   Get the string that should be shown for the error message on a given attribute in the given form context."
  form-impl/validation-error-message)

(defn field-context
  "Get the field context for a given form field. `env` is the rendering env (see `rendering-env`) and attribute
   is the full RAD attribute for the field in question.

   Returns live details about the given field of the form as a map containing:

   :value - The current field's value
   :invalid? - True if the field is marked complete AND is invalid. See `form-state` validation.
   :validation-message - The string that has been configured (or dynamically generated) to be the validation message. Only
                         available when `:invalid?` is true.
   :field-label - The desired label on the field
   :visible? - Indicates when the field should be shown/hidden
   :read-only? - Indicates when the field should not be editable
   :field-style-config - Additional options that were configured for the field as field-style-config.
   "
  [{:com.fulcrologic.rad.form/keys [form-instance] :as env} {::attr/keys [qualified-key] :as attribute}]
  (let [props              (comp/props form-instance)
        value              (or (computed-value env attribute)
                             (and attribute (get props qualified-key)))
        addl-props         (?! (field-style-config env attribute :input/props) env)
        invalid?           (invalid-attribute-value? env attribute)
        validation-message (when invalid? (validation-error-message env attribute))
        field-label        (field-label env attribute)
        visible?           (field-visible? form-instance attribute)
        omit-label?        (omit-label? form-instance attribute)
        read-only?         (read-only? form-instance attribute)]
    {:value              value
     :omit-label?        omit-label?
     :invalid?           invalid?
     :validation-message validation-message
     :field-label        field-label
     :read-only?         read-only?
     :visible?           visible?
     :field-style-config addl-props}))

(defmacro with-field-context
  "MACRO: Efficiently extracts the destructured values of `field-context` without actually issuing a
   function call. Can be used to improve overall rendering performance of form fields.

   Used just like a single `let` for form-context:

   ```
   (with-field-context [{:keys [value field-label]} (field-context env attribute)
                        additional-let-binding 42
                        ...]
     (dom/div :.field
       (dom/label field-label)
       (dom/input {:value value})))
   ```

   The FIRST binding MUST be for form context. The remaining ones are passed through untouched.

   Will only *compute* the elements desired and does not incur the form-context function call, intermediate
   map creation, or destructing overhead.
   "
  [bindings & body]
  (let [binding-syntax-error  (str "The binding of with-field-context must START with a destructuring map\n"
                                "and a call to field-context with the env and attribute for the field.\n"
                                "e.g. `[{:keys [value]} (field-context env attr)]`")
        e!                    #(throw (ex-info % {:tag :cljs/analysis-error}))
        all-bindings          (partition 2 bindings)
        form-context-binding  (first all-bindings)
        pass-through-bindings (drop 2 bindings)]
    (when-not (zero? (mod (count bindings) 2)) (e! "You must specify an even number of binding forms!"))
    (when-not (vector? bindings) (e! binding-syntax-error))
    (when-not (map? (first form-context-binding)) (e! binding-syntax-error))
    (when-not (seq? (second form-context-binding)) (e! binding-syntax-error))
    (when-not (= 3 (count (second form-context-binding))) (e! binding-syntax-error))
    (let [desired-keys     (-> form-context-binding (first) :keys set)
          source           (second form-context-binding)
          env-sym          (second source)
          attr-sym         (nth source 2)
          binding-forms    {'value              `(or (computed-value ~env-sym ~attr-sym)
                                                   (and ~attr-sym (get (comp/props ~'form-instance) ~'qualified-key)))
                            'invalid?           `(invalid-attribute-value? ~env-sym ~attr-sym)
                            'validation-message `(validation-error-message ~env-sym ~attr-sym)
                            'omit-label?        `(omit-label? ~'form-instance ~attr-sym)
                            'field-label        `(field-label ~env-sym ~attr-sym)
                            'visible?           `(field-visible? ~'form-instance ~attr-sym)
                            'read-only?         `(read-only? ~'form-instance ~attr-sym)
                            'field-style-config `(?! (field-style-config ~env-sym ~attr-sym :input/props) ~env-sym)}
          valid-keys       (set (clojure.core/keys binding-forms))
          invalid-keys     (set/difference desired-keys valid-keys)
          context-bindings (mapcat (fn [k] [k (get binding-forms k)]) desired-keys)]
      (when (empty? desired-keys)
        (e! (str "The destructuring in bindings must be a map with `:keys`.")))
      (when (seq invalid-keys)
        (e! (str "The following destructured items will never be present: " invalid-keys)))
      `(let [{:com.fulcrologic.rad.form/keys [~'form-instance]} ~env-sym
             {::attr/keys [~'qualified-key]} ~attr-sym
             ~@context-bindings
             ~@pass-through-bindings]
         ~@body))))

(defn form
  "Create a RAD form component. `options` is the map of form/Fulcro options. The `registry-key` is the globally
   unique name (as a keyword) that this component should be known by, and `render` is a `(fn [this props])` (optional)
   for rendering the body, which defaults to the built-in `render-layout`.

   WARNING: The macro version ensures that there is a constant react type to refer to. Using this function MAY cause
   hot code reload behaviors that rely on react-type to misbehave due to the mismatch (closure over old version)."
  ([registry-key options]
   (form registry-key options (fn [this props] (render-layout this props))))
  ([registry-key options render]
   (let [render          (fn [this]
                           (comp/wrapped-render this
                             (fn []
                               (let [props (comp/props this)]
                                 (render this props)))))
         component-class (volatile! nil)
         get-class       (fn [] @component-class)
         options         (assoc (convert-options get-class {:registry-key registry-key} options) :render render)
         constructor     (comp/react-constructor (get options :initLocalState))
         result          (comp/configure-component! constructor registry-key options)]
     (vreset! component-class result))))

(defn undo-via-load!
  "Undo all changes to the current form by reloading it from the server."
  [{:com.fulcrologic.rad.form/keys [master-form] :as _rendering-env}]
  (let [session-id (resolve-form-session-id master-form (comp/get-ident master-form))]
    (scf/send! master-form session-id :event/reload)))

#?(:clj
   (defmacro defunion
     "Create a union component out of two or more RAD forms. Such a union can be the target of to-one or to-many refs
      where the ref has the ao/targets option set (more than one possible target type). This allows heterogenous collections
      in subforms, or to-one items that can be created from a selection of valid types.  The RADForms supplied must all
      be valid targets for the reference edge in question."
     [sym & RADForms]
     (let [id-keys     `(mapv (comp ao/qualified-key fo/id comp/component-options) [~@RADForms])
           nspc        (if (comp/cljs? &env) (-> &env :ns :name str) (name (ns-name *ns*)))
           union-key   (keyword (str nspc) (name sym))
           ident-fn    `(fn [_# props#]
                          (some
                            (fn [k#]
                              (let [id# (get props# k#)]
                                (when (or (uuid? id#) (int? id#) (tempid/tempid? id#))
                                  [k# id#])))
                            ~id-keys))
           options-map {:query         `(fn [_#] (zipmap ~id-keys (map comp/get-query [~@RADForms])))
                        :ident         ident-fn
                        :componentName sym
                        :render        `(fn [this#]
                                          (comp/wrapped-render this#
                                            (fn []
                                              (core/when-let [props#   (comp/props this#)]
                                                [k#] (comp/get-ident this#)
                                                factory# (some (fn [c#]
                                                                 (let [ck# (-> c# comp/component-options fo/id ao/qualified-key)]
                                                                   (when (= ck# k#)
                                                                     (comp/computed-factory c# {:keyfn ck#}))))
                                                           [~@RADForms])
                                                (factory# props#)))))}]
       (if (comp/cljs? &env)
         `(do
            (declare ~sym)
            (let [options# ~options-map]
              (defonce ~(vary-meta sym assoc :jsdoc ["@constructor"])
                (comp/react-constructor nil))
              (com.fulcrologic.fulcro.components/configure-component! ~sym ~union-key options#)))
         `(do
            (declare ~sym)
            (let [options# ~options-map]
              (def ~(vary-meta sym assoc :once true)
                (com.fulcrologic.fulcro.components/configure-component! ~(str sym) ~union-key options#))))))))

(defn subform-rendering-env [parent-form-instance relation-key]
  (let [renv (rendering-env parent-form-instance)]
    (assoc renv
      :com.fulcrologic.rad.form/parent parent-form-instance
      :com.fulcrologic.rad.form/parent-relation relation-key)))

(defn render-subform
  "Render a RAD subform from a parent form. This can be used instead of a normal factory in order to avoid having
   to construct the proper computed props for the subform.

   parent-form-instance - The `this` of the parent form
   relation-key - The key (in props) of the subform(s) data
   ChildForm - The defsc-form component class to use for rendering the child
   extra-computed-props - optional. Things to merge into the computed props for the child."
  ([parent-form-instance relation-key ChildForm child-props]
   (render-subform parent-form-instance relation-key ChildForm child-props {}))
  ([parent-form-instance relation-key ChildForm child-props extra-computed-props]
   (let [id-key     (-> ChildForm comp/component-options fo/id ao/qualified-key)
         ui-factory (comp/computed-factory ChildForm {:keyfn id-key})
         renv       (subform-rendering-env parent-form-instance relation-key)]
     (ui-factory child-props (merge extra-computed-props renv)))))

(defn server-errors
  "Given the top-level form instance (this), returns a vector of maps. Each map should have a `:message` key, and MAY
   contain additional information if the back end added anything else to the error maps."
  [top-form-instance]
  (get (comp/props top-form-instance) :com.fulcrologic.rad.form/errors))

(defn trigger!
  "Trigger a statechart event on a form. You can use the rendering env `renv`, or if you want to
   trigger an event on a known top-level form you can do so with the arity-4 version with an
   `app-ish` (app or any component instance) and the top-level form's session-id.

   Prefer `scr/send-to-self!` from within a routed form component instead of this function."
  ([renv event] (trigger! renv event {}))
  ([{:com.fulcrologic.rad.form/keys [master-form form-instance] :as renv} event event-data]
   (let [form-ident (comp/get-ident master-form)
         session-id (resolve-form-session-id master-form form-ident)]
     (scf/send! form-instance session-id event event-data)))
  ([app-ish form-session-id event event-data]
   (scf/send! app-ish form-session-id event event-data)))

(defn form-route-state
  "Creates a routing state for a RAD form. Uses `istate` to invoke the form's
   co-located statechart as a child, providing full lifecycle management via the
   statecharts invoke mechanism (parent-child communication, automatic lifecycle,
   route-guarding through child chart).

   The routing event data should include `:id` and optionally `:params`. If `:id` is a tempid,
   the form starts in create mode; otherwise it starts in edit mode.

   Options are the same as `scr/istate`:

   * `:route/target` - (required) The form component class or registry key.
   * `:route/params` - (optional) Set of keywords for route parameters.
     Defaults to `#{:id}` since every form edit/create routes with `:id`. Pass an
     explicit set (which should include `:id`) to extend the captured params.

   See `scr/istate` for full option details."
  [props]
  (scr/istate
    (-> props
      (update :route/params (fn [p] (or p #{:id})))
      (assoc :invoke-params
        {:fulcro/aliases {:confirmation-message [:actor/form :ui/confirmation-message]
                          :route-denied?        [:actor/form :ui/route-denied?]
                          :server-errors        [:actor/form :com.fulcrologic.rad.form/errors]}}))
    (exit-fn [{:fulcro/keys [app]} {:route/keys [idents]} & _]
      (when-let [form-ident (get idents (rc/class->registry-key (:route/target props)))]
        [(fops/apply-action update ::form-session-ids dissoc form-ident)
         (ops/delete [:route/idents form-ident])]))))

(defn edit!
  "Route to a form and start an edit on the given `id`."
  ([app-ish Form id]
   (edit! app-ish Form id {}))
  ([app-ish Form id params]
   (scr/route-to! app-ish Form {:id id})))

(defn create!
  "Route to a form and start creating a new entity."
  ([app-ish Form]
   (edit! app-ish Form (tempid/tempid) {}))
  ([app-ish Form params]
   (edit! app-ish Form (tempid/tempid) params)))
