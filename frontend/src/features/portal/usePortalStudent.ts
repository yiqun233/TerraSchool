import { useState } from "react";
import { useQuery } from "@tanstack/react-query";
import { useSession } from "../../app/session";
import { portalStudents } from "./portalClient";

export function usePortalStudent() {
  const { permissions } = useSession();
  const key = "portal-student:" + permissions?.accountId;
  const [choice, setChoice] = useState(() => sessionStorage.getItem(key));
  const students = useQuery({
    queryKey: ["portal-students", key],
    queryFn: portalStudents,
    staleTime: 0,
    gcTime: 0,
    refetchOnMount: "always",
  });
  const studentId = students.data?.find((s) => s.id === choice)?.id;
  function setStudentId(id?: string) {
    if (id) sessionStorage.setItem(key, id);
    else sessionStorage.removeItem(key);
    setChoice(id ?? null);
  }
  return { students, studentId, setStudentId };
}
