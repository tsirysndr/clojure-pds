(ns pds.oauth.permissions
  "Direct and transitional OAuth permissions. Resource operations enforce their
  parameters inside the authenticated mutation, after endpoint admission."
  (:require [clojure.string :as str]
            [pds.oauth.scope :as scope]
            [pds.protocol.syntax :as syntax]))

(defn denied! []
  (throw (ex-info "The application has not been granted this permission"
                  {:xrpc true :status 403 :error "insufficient_scope"})))
(defn scopes [account] (set (str/split (:oauth-scope account "") #" ")))
(defn- grants [account resource] (filter #(= resource (:resource %)) (mapcat scope/permissions (or (:oauth-permissions account) (str/split (:oauth-scope account "") #" ")))))
(defn- generic? [account] (contains? (scopes account) "transition:generic"))
(defn- resource! [account resource]
  (when-not (or (generic? account) (seq (grants account resource))) (denied!)))
(defn email? [account]
  (or (nil? (:oauth-scope account)) (contains? (scopes account) "transition:email")
      (some #(= "email" (:attribute %)) (grants account :account))))
(defn account! [account attribute action]
  (when (and (:oauth-scope account)
             (not-any? #(and (= attribute (:attribute %))
                             (or (= "manage" (:action %)) (= action (:action %)))) (grants account :account)))
    (denied!)))
(defn identity! [account attribute]
  (when (and (:oauth-scope account)
             (not-any? #(or (= "*" (:attribute %)) (= attribute (:attribute %))) (grants account :identity)))
    (denied!)))
(defn repo! [account collection action]
  (when (and (:oauth-scope account) (not (generic? account))
             (not-any? #(and ((:actions %) (name action))
                            (or ((:collections %) "*") ((:collections %) collection))) (grants account :repo)))
    (denied!)))
(defn blob! [account mime]
  (when (and (:oauth-scope account) (not (generic? account))
             (not-any? (fn [{:keys [accept]}]
                         (some #(or (= % "*/*") (= % mime)
                                    (and (str/ends-with? % "/*") (str/starts-with? mime (subs % 0 (dec (count %)))))) accept))
                       (grants account :blob)))
    (denied!)))
(defn rpc! [account method audience]
  (when-not (and (syntax/nsid? method) (string? audience)) (denied!))
  (when-not
    (or (some #(and (or (= "*" (:audience %)) (= audience (:audience %)))
                    (or ((:methods %) "*") ((:methods %) method))) (grants account :rpc))
        (and (generic? account)
             (not= "com.atproto.server.createaccount" (str/lower-case method))
             (or (not (str/starts-with? (str/lower-case method) "chat.bsky."))
                 ((scopes account) "transition:chat.bsky"))))
    (denied!)))
(defn space! [account authority type key op collection]
  (when (:oauth-scope account)
    (when-not
      (some (fn [g]
              (and (or (= "*" (:space-type g)) (= type (:space-type g)))
                   (or (= "*" (:authority g)) (= authority (:authority g))
                       (and (= "self" (:authority g)) (= authority (:did account))))
                   (or (= "*" (:skey g)) (= key (:skey g)))
                   (cond
                     (= op :read) (some (:actions g) ["read_self" "read"])
                     collection (and ((:actions g) op) (or ((:collections g) "*") ((:collections g) collection)))
                     :else ((:manage g) op))))
            (grants account :space))
      (denied!))))

(defn endpoint! [account request]
  (when-not ((scopes account) "atproto") (denied!))
  (if (::proxy request)
    (resource! account :rpc)
    (case (:uri request)
      ("/xrpc/com.atproto.memberspace.listMembers"
       "/xrpc/com.atproto.memberspace.putMembers"
       "/xrpc/com.atproto.memberspace.removeMembers"
       "/xrpc/com.atproto.space.applyWrites"
       "/xrpc/com.atproto.space.clearRecords"
       "/xrpc/com.atproto.space.createRecord"
       "/xrpc/com.atproto.space.createSpace"
       "/xrpc/com.atproto.space.deleteRecord"
       "/xrpc/com.atproto.space.deleteSpace"
       "/xrpc/com.atproto.space.getBlob"
       "/xrpc/com.atproto.space.getRecord"
       "/xrpc/com.atproto.space.getSpace"
       "/xrpc/com.atproto.space.listBlobs"
       "/xrpc/com.atproto.space.listRecords"
       "/xrpc/com.atproto.space.listSpaces"
       "/xrpc/com.atproto.space.putRecord"
       "/xrpc/com.atproto.space.updateSpace") (when-not (seq (grants account :space)) (denied!))
      ("/xrpc/com.atproto.server.getSession" "/xrpc/com.atproto.identity.getRecommendedDidCredentials"
       "/xrpc/com.atproto.repo.listMissingBlobs") nil
      ("/xrpc/com.atproto.server.requestEmailConfirmation" "/xrpc/com.atproto.server.confirmEmail"
       "/xrpc/com.atproto.server.requestEmailUpdate" "/xrpc/com.atproto.server.updateEmail") (account! account "email" "manage")
      "/xrpc/com.atproto.repo.importRepo" (account! account "repo" "manage")
      "/xrpc/com.atproto.identity.updateHandle" (identity! account "handle")
      ("/xrpc/com.atproto.identity.requestPlcOperationSignature" "/xrpc/com.atproto.identity.signPlcOperation"
       "/xrpc/com.atproto.identity.submitPlcOperation") (identity! account "*")
      ("/xrpc/com.atproto.repo.createRecord" "/xrpc/com.atproto.repo.putRecord"
       "/xrpc/com.atproto.repo.deleteRecord" "/xrpc/com.atproto.repo.applyWrites") (resource! account :repo)
      "/xrpc/com.atproto.repo.uploadBlob" (resource! account :blob)
      "/xrpc/com.atproto.server.getServiceAuth" (resource! account :rpc)
      ("/xrpc/app.bsky.actor.getPreferences" "/xrpc/app.bsky.actor.putPreferences") (resource! account :rpc)
      (denied!))))
