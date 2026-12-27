(ns pds.space-scope-test
  (:require [clojure.test :refer [deftest is]]
            [pds.oauth.par :as par]
            [pds.oauth.permissions :as permissions]
            [pds.oauth.scope :as scope]))

(deftest redth-par
  (let [value "atproto blob:image/* include:at.redth.authParticipate include:org.atgrp.authParticipate space:org.atgrp.members?authority=*&action=read_self"
        url "https://redth.at/oauth/callback"
        params {"scope" value "redirect_uri" url "response_mode" "fragment" "response_type" "code"
                "state" "test-state" "code_challenge_method" "S256" "code_challenge" (apply str (repeat 43 "A"))}
        client {:client-id "https://redth.at/oauth-client-metadata.json"
                :metadata {"scope" value "redirect_uris" [url] "application_type" "web"}}
        account {:oauth-scope value :did "did:plc:alice"}]
    (is (= value (get (par/parameters! client params) "scope")))
    (is (nil? (permissions/space! account "did:plc:bob" "org.atgrp.members" "one" :read nil)))
    (is (thrown? Exception (permissions/space! account "did:plc:bob" "org.atgrp.members" "one" "create" "org.atgrp.confirmation")))
    (is (thrown? Exception (permissions/space! account "did:plc:bob" "org.atgrp.meta" "one" :read nil)))
    (is (not (scope/supported? "space:org.atgrp.members?action=unknown")))))
