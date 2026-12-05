The Bouncy Castle TLS jars in this directory provide TLS 1.2 for secure
Eaglercraft WebSocket connections on older Android versions.

Dependencies are declared in ../pom.xml. To refresh and prepare the jars, run:

    mvn -f client/pom.xml dependency:copy-dependencies
    python3 client/prepare-tls-jars.py

The preparation step removes Java multi-release classes unsupported by the
legacy Android dx tool and removes signatures invalidated by that filtering.
The jars are distributed under the Bouncy Castle license. See
../assets/THIRD_PARTY_NOTICES.txt.
