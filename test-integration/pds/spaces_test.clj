(ns pds.spaces-test
  (:require [clojure.test :refer [deftest is use-fixtures]]
            [pds.app :as app]
            [pds.blobs :as blobs]
            [pds.db :as db]
            [pds.db-test :as fixture]
            [pds.http :as http]
            [pds.protocol.codec :as codec]
            [pds.server-api-test :as api])
  (:import [java.net.http HttpClient]))

(use-fixtures :each fixture/isolated-database)

(deftest private-spaces
  (let [settings (api/settings)
        ds fixture/*ds*
        _ (db/migrate! ds)
        server (http/start! settings (app/handler settings ds))]
    (try
      (with-open [client (HttpClient/newHttpClient)]
        (let [call #(api/xrpc client (:port server) %1 (str "com.atproto." %2) %3 %4)
              create #(get (call "POST" "server.createAccount"
                                 {"handle" (str % ".example.com") "email" (str % "@example.com")
                                  "password" "correct-password"} nil) :body)
              alice (create "alice") bob (create "bob")
              did (get alice "did") token (get alice "accessJwt")
              post #(call "POST" %1 %2 token)
              query #(call "GET" % nil token)
              space (str "at:space/" did "/com.example.group/one")
              policy {"$type" "com.atproto.memberspace.policy" "publishMembers" true}
              input {"spaceType" "com.example.group" "skey" "one" "policy" policy}
              params {"space" space "repo" did}
              qs (str "?space=" space "&repo=" did)
              coll "com.example.note"
              key (assoc params "collection" coll "rkey" "one")
              record {"$type" coll "text" "private"}
              write (assoc key "record" record)
              batch {"$type" "com.atproto.space.applyWrites#create" "collection" coll "rkey" "two" "value" record}]
          (is (= space (get-in (post "space.createSpace" input) [:body "space"])))
          (is (= "SpaceAlreadyExists" (get-in (post "space.createSpace" input) [:body "error"])))
          (is (= false (get-in (query (str "space.getSpace?space=" space)) [:body "policy" "publicRead"])))
          (is (= space (get-in (query "space.listSpaces") [:body "spaces" 0 "space"])))
          (is (= 200 (:status (post "memberspace.putMembers" {"space" space "members" [{"did" (get bob "did") "read" true "write" false}]}))))
          (is (= (get bob "did") (get-in (query (str "memberspace.listMembers?space=" space)) [:body "members" 0 "did"])))
          (is (= 200 (:status (post "memberspace.removeMembers" {"space" space "dids" [(get bob "did")]}))))
          (is (= 200 (:status (post "space.updateSpace" {"space" space "policy" {"$type" "com.atproto.personalspace.policy"}}))))
          (is (= 200 (:status (post "space.createRecord" write))))
          (is (= 403 (:status (call "POST" "space.putRecord" write (get bob "accessJwt")))))
          (is (= 400 (:status (call "GET" (str "space.listRecords" qs) nil (get bob "accessJwt")))))
          (is (= record (get-in (query (str "space.getRecord" qs "&collection=" coll "&rkey=one")) [:body "value"])))
          (is (= "RecordAlreadyExists" (get-in (post "space.applyWrites" (assoc params "writes" [batch batch])) [:body "error"])))
          (is (= 1 (count (get-in (query (str "space.listRecords" qs)) [:body "records"]))))
          (is (= 200 (:status (post "space.applyWrites" (assoc params "writes" [batch])))))
          (let [bytes (codec/utf8 "private")
                cid (codec/cid 85 bytes)
                blob {"$type" "blob" "ref" {"$link" cid} "mimeType" "text/plain" "size" 7}]
            (db/transact! ds #(blobs/store! % settings did bytes "text/plain"))
            (is (= 200 (:status (post "space.putRecord" (assoc key "record" (assoc record "file" blob))))))
            (is (= [cid] (get-in (query (str "space.listBlobs" qs)) [:body "cids"])))
            (is (= "private" (codec/text (:raw (query (str "space.getBlob" qs "&cid=" cid))))))
            (is (= 400 (:status (query (str "sync.getBlob?did=" did "&cid=" cid))))))
          (is (= 200 (:status (post "space.deleteRecord" key))))
          (is (= 200 (:status (post "space.clearRecords" params))))
          (is (= [] (get-in (query (str "space.listRecords" qs)) [:body "records"])))
          (is (= 200 (:status (post "space.deleteSpace" {"space" space}))))))
      (finally ((:stop! server))))))
