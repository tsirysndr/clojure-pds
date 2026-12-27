(ns pds.api.spaces
  "Account-local spaces. The account lock held by authenticated serializes
   record changes, policy publication, and blob reference updates."
  (:require [clojure.data.json :as json]
            [clojure.string :as str]
            [pds.api.server :as server]
            [pds.auth :as auth]
            [pds.blob-refs :as refs]
            [pds.blobs :as blobs]
            [pds.db :as db]
            [pds.errors :as errors]
            [pds.lexicon :as lexicon]
            [pds.oauth.permissions :as permissions]
            [pds.protocol.codec :as codec]
            [pds.protocol.syntax :as syntax]
            [pds.repo :as repo]
            [pds.request :as request]
            [pds.xrpc :as xrpc]))

(def member-policy "com.atproto.memberspace.policy")
(def member-type "com.atproto.memberspace.member")
(def policy-type "com.atproto.space.policy")
(def batch-prefix "com.atproto.space.applyWrites#")
(defn- fail! [code] (errors/raise! 400 code code))
(defn- normalize [p]
  (case (get p "$type")
    "com.atproto.personalspace.policy" (select-keys p ["$type"])
    "com.atproto.memberspace.policy"
    (merge {"publicRead" false "publicWrite" false "publishMembers" false "publishPolicy" false}
           (select-keys p ["$type" "publicRead" "publicWrite" "publishMembers" "publishPolicy" "allowedApps"]))
    "com.atproto.managedspace.policy"
    (let [[did fragment & extra] (str/split (get p "managingApp") #"#" -1)]
      (when-not (and (syntax/did? did) fragment (re-matches #"[a-zA-Z0-9._~-]+" fragment) (nil? extra))
        (errors/invalid! "Expected a DID and service fragment"))
      (merge {"publishPolicy" false} (select-keys p ["$type" "managingApp" "publishPolicy"])))
    (fail! "UnsupportedPolicy")))

(defn- page [key limit rows cursor-fn item-fn]
  (cond-> {key (mapv item-fn rows)}
    (= limit (count rows)) (assoc :cursor (cursor-fn (last rows)))))

(defn- list-spaces [conn did p]
  (let [limit (request/limit! p 50 100)
        rows (db/query conn "SELECT uri, rev FROM spaces WHERE owner=? AND deleted=0 AND uri>?
                             AND authority=coalesce(?,authority) AND space_type=coalesce(?,space_type)
                             ORDER BY uri LIMIT ?"
                       did (get p "cursor" "") (get p "spaceDid") (get p "spaceType") limit)]
    (page :spaces limit rows :uri #(cond-> {:space (:uri %)} (:rev %) (assoc :repoRev (:rev %))))))

(defn- advance! [{:keys [conn did space rev]}]
  (db/execute! conn "UPDATE spaces SET rev=? WHERE owner=? AND uri=?" (repo/next-tid rev) did space))

(defn- store! [{:keys [conn did space]} path value]
  (let [native (try (codec/from-json value) (catch Exception _ (errors/invalid! "Invalid record")))
        data (codec/encode native)
        cid (codec/cid data)]
    (when (> (alength data) 1000000) (errors/raise! 413 "PayloadTooLarge" "Record too large"))
    (repo/check-blobs! conn did native)
    (db/execute! conn "INSERT INTO space_records(owner,space,path,cid,content) VALUES (?,?,?,?,?)
                       ON CONFLICT(owner,space,path) DO UPDATE SET cid=excluded.cid,content=excluded.content"
                 did space path cid (json/write-str value))
    (db/execute! conn "DELETE FROM space_blob_refs WHERE did=? AND space=? AND path=?" did space path)
    (doseq [id (refs/references native)]
      (when-not (blobs/metadata conn did id) (fail! "BlobNotFound"))
      (db/execute! conn "INSERT INTO space_blob_refs(did,space,path,cid) VALUES (?,?,?,?)" did space path id))
    cid))

(defn- delete! [{:keys [conn did space]} path]
  (db/execute! conn "DELETE FROM space_records WHERE owner=? AND space=? AND path=?" did space path))

(defn- member-path [id] (str member-type "/" (str/replace id "%3A" ":")))
(defn- publish! [ctx member]
  (store! ctx (member-path (get member "did")) (assoc (dissoc member "did") "$type" member-type)))

(defn- set-policy! [{:keys [conn did space policy] :as ctx} new-policy]
  (let [path (str policy-type "/self")
        toggle (not= (boolean (get policy "publishMembers")) (boolean (get new-policy "publishMembers")))
        changed (when toggle
                  (if (get new-policy "publishMembers")
                    (let [rows (db/query conn "SELECT info FROM space_members WHERE owner=? AND space=?" did space)]
                      (doseq [r rows] (publish! ctx (json/read-str (:info r))))
                      (seq rows))
                    (pos? (db/execute! conn "DELETE FROM space_records WHERE owner=? AND space=? AND path>? AND path<?"
                                       did space (str member-type "/") (str member-type "0")))))]
    (when-not (= member-policy (get new-policy "$type"))
      (db/execute! conn "DELETE FROM space_members WHERE owner=? AND space=?" did space))
    (db/execute! conn "UPDATE spaces SET policy=?,deleted=0 WHERE owner=? AND uri=?" (json/write-str new-policy) did space)
    (if (get new-policy "publishPolicy")
      (store! ctx path {"$type" policy-type "policy" new-policy})
      (delete! ctx path))
    (when (or changed (get policy "publishPolicy") (get new-policy "publishPolicy")) (advance! ctx))))

(defn- members! [{:keys [conn did space policy] :as ctx} op p]
  (when-not (= member-policy (get policy "$type")) (fail! "PolicyMismatch"))
  (case op
    "listMembers"
    (let [limit (request/limit! p 100 1000)
          rows (db/query conn "SELECT did,info FROM space_members WHERE owner=? AND space=? AND did>? ORDER BY did LIMIT ?"
                         did space (get p "cursor" "") limit)]
      (cond-> {:members (mapv #(json/read-str (:info %)) rows)}
        (seq rows) (assoc :cursor (:did (last rows)))))
    "putMembers"
    (do (doseq [m (get p "members")]
          (let [member (select-keys m ["did" "read" "write"])]
            (db/execute! conn "INSERT INTO space_members(owner,space,did,info) VALUES (?,?,?,?)
                               ON CONFLICT(owner,space,did) DO UPDATE SET info=excluded.info"
                         did space (get member "did") (json/write-str member))
            (when (get policy "publishMembers") (publish! ctx member))))
        (when (and (get policy "publishMembers") (seq (get p "members"))) (advance! ctx)))
    "removeMembers"
    (let [deleted (reduce + 0 (for [id (get p "dids")]
                               (do (delete! ctx (member-path id))
                                   (db/execute! conn "DELETE FROM space_members WHERE owner=? AND space=? AND did=?" did space id))))]
      (when (and (pos? deleted) (get policy "publishMembers")) (advance! ctx)))))

(defn- clear! [{:keys [conn did space] :as ctx} all?]
  (let [old (db/query conn "SELECT DISTINCT cid FROM space_blob_refs WHERE did=? AND space=?" did space)
        n (if all?
            (db/execute! conn "DELETE FROM space_records WHERE owner=? AND space=?" did space)
            (db/execute! conn "DELETE FROM space_records WHERE owner=? AND space=? AND path<>? AND NOT (path>? AND path<?)"
                         did space (str policy-type "/self") (str member-type "/") (str member-type "0")))]
    (blobs/remove-unreferenced! conn did (map :cid old))
    (when (pos? n) (advance! ctx))
    {}))

(defn- manage! [{:keys [conn did space policy authority] :as ctx} op p]
  (when-not (= authority did) (fail! "NotAuthorized"))
  (when-not (or policy (= op "createSpace") (and (= op "deleteSpace") (:deleted ctx)))
    (fail! "SpaceNotFound"))
  (case op
    "createSpace"
    (do (when policy (fail! "SpaceAlreadyExists"))
        (db/execute! conn "INSERT INTO spaces(owner,uri,authority,space_type) VALUES (?,?,?,?) ON CONFLICT DO NOTHING"
                     did space did (get p "spaceType"))
        (set-policy! ctx (normalize (get p "policy")))
        {:space space})
    "getSpace" {:space space :policy policy}
    "updateSpace" (set-policy! ctx (normalize (get p "policy")))
    "deleteSpace"
    (do (clear! ctx true)
        (db/execute! conn "DELETE FROM space_members WHERE owner=? AND space=?" did space)
        (db/execute! conn "UPDATE spaces SET deleted=1,policy=NULL,rev=NULL WHERE owner=? AND uri=?" did space))
    (members! ctx op p)))

(defn- write-one! [{:keys [conn did space prefix] :as ctx} op w validate]
  (let [coll (get w "collection") key (or (get w "rkey") (repo/next-tid))
        path (str coll "/" key)
        _ (when (#{member-type policy-type} coll) (errors/invalid! "Reserved space collection"))
        exists? (seq (db/query conn "SELECT 1 FROM space_records WHERE owner=? AND space=? AND path=?" did space path))
        old (db/query conn "SELECT cid FROM space_blob_refs WHERE did=? AND space=? AND path=?" did space path)]
    (permissions/space! (:account ctx) (:authority ctx) (:type ctx) (:key ctx)
                        (case op "put" (if exists? "update" "create") "remove" "delete" op) coll)
    (when (and (= "create" op) exists?) (fail! "RecordAlreadyExists"))
    (when (and (#{"delete" "update"} op) (not exists?)) (fail! "RecordNotFound"))
    {:prior (map :cid old)
     :changed (or exists? (not= op "remove"))
     :result
     (if (#{"delete" "remove"} op)
       (do (delete! ctx path) {})
       (let [value (get w "value")
             _ (when-not (= coll (get value "$type")) (errors/invalid! "Mismatched record type"))
             native (try (codec/from-json value) (catch Exception _ (errors/invalid! "Invalid record")))
             status (lexicon/validate-record! coll key native validate)]
         (cond-> {:uri (str prefix path) :cid (store! ctx path value)}
           status (assoc :validationStatus status))))}))

(defn- writes! [{:keys [conn did space authority type policy] :as ctx} op p]
  (let [batch? (= op "applyWrites")
        writes (if batch? (get p "writes") [(assoc p "value" (get p "record"))])]
    (when (> (count writes) 200) (errors/invalid! "Too many writes"))
    (when (and (seq writes) (not= op "deleteRecord"))
      (when (and (= authority did) (nil? policy)) (fail! "SpaceNotFound"))
      (db/execute! conn "INSERT INTO spaces(owner,uri,authority,space_type) VALUES (?,?,?,?) ON CONFLICT DO NOTHING"
                   did space authority type))
    (let [results (mapv (fn [w]
                          (let [action (if batch? (subs (get w "$type") (count batch-prefix))
                                         ({"createRecord" "create" "putRecord" "put" "deleteRecord" "remove"} op))
                                result (write-one! ctx action w (get p "validate"))]
                            (if batch? (assoc-in result [:result :$type] (str batch-prefix action "Result")) result)))
                        writes)]
      (blobs/remove-unreferenced! conn did (mapcat :prior results))
      (when (some :changed results) (advance! ctx))
      (if batch? {:results (mapv :result results)} (:result (first results))))))

(defn- read! [{:keys [conn did space prefix settings]} op p]
  (case op
    "getRecord"
    (let [path (str (get p "collection") "/" (get p "rkey"))
          row (first (db/query conn "SELECT cid,content FROM space_records WHERE owner=? AND space=? AND path=?" did space path))]
      (when-not row (fail! "RecordNotFound"))
      {:uri (str prefix path) :cid (:cid row) :value (json/read-str (:content row))})
    "listRecords"
    (let [limit (request/limit! p 50 1000)
          coll (get p "collection")
          cursor (get p "cursor")
          _ (when (and cursor (not (str/starts-with? cursor prefix))) (fail! "InvalidCursor"))
          rows (db/query conn "SELECT path,cid,content FROM space_records WHERE owner=? AND space=?
                               AND path>? AND path<? ORDER BY path DESC LIMIT ?"
                         did space (if coll (str coll "/") "")
                         (first (sort [(if coll (str coll "0") "~") (if cursor (subs cursor (count prefix)) "~")])) limit)]
      (page :records limit rows #(str prefix (:path %))
            (fn [row]
              (let [[c k] (str/split (:path row) #"/")]
                (cond-> {:collection c :rkey k :cid (:cid row)}
                  (not= "true" (get p "excludeValues")) (assoc :value (json/read-str (:content row))))))))
    "listBlobs"
    (let [limit (request/limit! p 500 1000)
          rows (db/query conn "SELECT DISTINCT r.cid FROM space_blob_refs r JOIN blobs b ON b.did=r.did AND b.cid=r.cid
                               WHERE r.did=? AND r.space=? AND r.cid>? AND b.takedown_ref IS NULL ORDER BY r.cid LIMIT ?"
                         did space (get p "cursor" "") limit)]
      (page :cids limit rows :cid :cid))
    "getBlob"
    (let [cid (get p "cid")]
      (when-not (seq (db/query conn "SELECT 1 FROM space_blob_refs WHERE did=? AND space=? AND cid=?" did space cid))
        (fail! "BlobNotFound"))
      (let [blob (blobs/read! conn settings did cid)]
        {:status 200 :body (:content blob)
         :headers {"Content-Type" (:mime_type blob) "X-Content-Type-Options" "nosniff"
                   "Content-Security-Policy" "default-src 'none'; sandbox"
                   "Content-Disposition" (str "attachment; filename=\"" cid "\"")}}))))

(def management #{"createSpace" "getSpace" "updateSpace" "deleteSpace" "putMembers" "listMembers" "removeMembers"})
(def empty-ops #{"updateSpace" "deleteSpace" "putMembers" "removeMembers"})
(def reads #{"getRecord" "listRecords" "getBlob" "listBlobs"})

(defn- dispatch [conn settings account op p]
  (let [did (:did account)]
  (if (= op "listSpaces")
    (do (permissions/space! account (get p "spaceDid" "*") (get p "spaceType" "*") "*" :read nil)
        (list-spaces conn did p))
    (let [space (if (= op "createSpace")
                  (str "at:space/" did "/" (get p "spaceType") "/" (or (get p "skey") (repo/next-tid)))
                  (get p "space"))
          [_ authority type skey] (str/split space #"/")
          row (first (db/query conn "SELECT policy,rev,deleted FROM spaces WHERE owner=? AND uri=?" did space))
          ctx {:account account :key skey :conn conn :settings settings :did did :authority authority :type type :space space
               :prefix (str space "/" did "/") :policy (some-> (:policy row) json/read-str)
               :deleted (= 1 (:deleted row)) :rev (:rev row)}]
      (case op
        "createSpace" (permissions/space! account authority type skey "create" nil)
        ("updateSpace" "putMembers" "removeMembers") (permissions/space! account authority type skey "update" nil)
        "deleteSpace" (permissions/space! account authority type skey "delete" nil)
        "clearRecords" (permissions/space! account authority type skey "delete" "*")
        (when (or (reads op) (management op)) (permissions/space! account authority type skey :read nil)))
      (cond
        (management op) (manage! ctx op p)
        (not= did (get p "repo")) (if (reads op) (fail! "RepoNotFound") (errors/raise! 403 "Forbidden" "Wrong writer"))
        (reads op) (read! ctx op p)
        (= op "clearRecords") (clear! ctx false)
        :else (writes! ctx op p))))))

(defn routes [ds settings]
  (into {}
    (for [op (concat management reads ["listSpaces" "createRecord" "putRecord" "deleteRecord" "applyWrites" "clearRecords"])
          :let [method (if (or (str/starts-with? op "get") (str/starts-with? op "list")) :get :post)
                nsid (str "com.atproto." (if (str/ends-with? op "Members") "memberspace." "space.") op)]]
      [(str "/xrpc/" nsid)
       {:method method
        :handler (server/authenticated ds settings
                   (fn [conn account r]
                     (when-not (:oauth-scope account) (auth/require-primary! account))
                     (let [params ((if (= method :get) request/query-params request/json-body) r)
                           result (dispatch conn settings account op params)]
                       (assoc-in (cond
                                   (empty-ops op) {:status 200 :headers {} :body ""}
                                   (= op "getBlob") result
                                   :else (xrpc/response 200 result))
                                 [:headers "Cache-Control"] "no-store"))))}])))
