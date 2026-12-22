from tests.test_reading import API, BASE, TOPIC, P, login, opened


def test_mobile_reads_preserve_body_and_negotiation(tmp_path):
    with opened(tmp_path) as (c, _):
        headers = login(c)
        token = c.post(API + "auth/tokens", json={"name": "mobile fixture"}).json()[
            "token"
        ]
        content = "夏日出行 " + "".join(
            f"测试段落 {i}，沿江骑行。\n" for i in range(850)
        )
        payload = {
            "platform": P,
            "platformId": TOPIC,
            "recordType": "post",
            "title": "夏日出行",
            "content": content,
            "captureTime": 1739000000000,
        }
        assert (
            c.post(API + "sync/push", json={"records": [payload]}).json()[
                "recordsInserted"
            ]
            == 1
        )
        endpoint = API + "records/by-identity"
        params = {"platform": P, "platform_id": TOPIC}

        def read(accept, **extra):
            response = c.get(
                endpoint,
                params=params,
                headers={**headers, "Accept-Encoding": accept, **extra},
            )
            assert response.status_code == 200
            return response

        browser = read("gzip")
        assert not browser.headers.get("Content-Encoding")
        c.cookies.clear()
        headers["Authorization"] = "Bearer " + token
        raw = read("identity")
        compressed = read("gzip")
        assert compressed.headers["Content-Encoding"] == "gzip"
        assert set(raw.headers["Vary"].split(", ")) == set(
            compressed.headers["Vary"].split(", ")
        )
        assert {"accept-encoding", "sec-fetch-site"} <= {
            k.lower().strip() for k in compressed.headers["Vary"].split(",")
        }
        assert (
            compressed.headers["Content-Security-Policy"]
            == raw.headers["Content-Security-Policy"]
        )
        assert compressed.content == raw.content == browser.content
        assert compressed.json()["record"]["content"] == content
        assert int(compressed.headers["Content-Length"]) < len(raw.content)
        for accept, extra in (
            ("br", {}),
            ("gzip;q=0", {}),
            ("gzip", {"Range": "bytes=0-80"}),
            ("gzip", {"Cache-Control": "no-transform"}),
        ):
            response = read(accept, **extra)
            assert not response.headers.get("Content-Encoding")
            assert response.content == raw.content
        small = c.get(
            BASE + "collection/list", headers={**headers, "Accept-Encoding": "gzip"}
        )
        assert small.status_code == 200 and not small.headers.get("Content-Encoding")
        headers["X-Archive-Id"] = "unrelated"
        invalid = c.get(
            endpoint, params=params, headers={**headers, "Accept-Encoding": "gzip"}
        )
        assert invalid.status_code == 409 and not invalid.headers.get(
            "Content-Encoding"
        )
        assert (
            c.get(
                endpoint, params=params, headers={"Accept-Encoding": "gzip"}
            ).status_code
            == 401
        )
