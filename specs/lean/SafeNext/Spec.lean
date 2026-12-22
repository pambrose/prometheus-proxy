import SafeNext.Model

/-!
# A page of the dashboard
-/

namespace SafeNext

/-- A page of the dashboard at `routeBase`, but its login page. -/
def DashboardPage (pagePath routeBase : Text) : Prop :=
  (routeBase = [] ∨ pagePath = routeBase ∨ routeBase ++ ['/'] <+: pagePath) ∧
    pagePath ≠ routeBase ++ "/login".toList

end SafeNext
