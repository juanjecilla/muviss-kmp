import AuthenticationServices
import Shared
import UIKit

/// Shows the sign-in page in ASWebAuthenticationSession (#33). Which URL gets
/// here, and what happens to the redirect, is Kotlin's: see IosAuthSession.
/// Called on the main thread only.
final class AuthSessionLauncher: NSObject, IosAuthSessionLauncher, ASWebAuthenticationPresentationContextProviding {
    // The session holds its context provider weakly, and nothing else holds the session.
    private var session: ASWebAuthenticationSession?
    private weak var anchor: UIWindow?

    func start(
        url: String,
        callbackScheme: String,
        anchor: UIWindow,
        onFinished: @escaping (String?, KotlinBoolean) -> Void
    ) -> Bool {
        guard let pageURL = URL(string: url) else { return false }

        // A new attempt replaces an unfinished one, whose PKCE verifier is already gone.
        let previous = session
        session = nil
        previous?.cancel()

        var attempt: ASWebAuthenticationSession?
        let created = ASWebAuthenticationSession(url: pageURL, callback: .customScheme(callbackScheme)) { [weak self] callbackURL, error in
            DispatchQueue.main.async {
                // Only the current attempt reports. One that failed to start fell back to the browser.
                defer { attempt = nil }
                guard let self, let current = self.session, current === attempt else { return }
                self.session = nil
                let cancelled = (error as? ASWebAuthenticationSessionError)?.code == .canceledLogin
                onFinished(callbackURL?.absoluteString, KotlinBoolean(bool: cancelled))
            }
        }
        attempt = created
        created.presentationContextProvider = self
        // Keeps the browser's cookies, so someone already signed in to the provider is not asked again.
        created.prefersEphemeralWebBrowserSession = false
        self.anchor = anchor
        guard created.start() else {
            attempt = nil
            return false
        }
        session = created
        return true
    }

    func presentationAnchor(for session: ASWebAuthenticationSession) -> ASPresentationAnchor {
        anchor ?? ASPresentationAnchor()
    }
}
